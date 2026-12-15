package com.example.groups

import android.content.Context
import android.content.Intent
import android.util.Log
import com.example.R
import com.example.data.DuroodRepository
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Source
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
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
        return prefs.getStringSet(seenKey(userId), emptySet()) ?: emptySet()
    }

    fun markSeen(context: Context, userId: String, celebrationId: String) {
        if (celebrationId.isBlank()) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val updated = (prefs.getStringSet(seenKey(userId), emptySet()) ?: emptySet()).toMutableSet()
        if (updated.add(celebrationId)) {
            prefs.edit().putStringSet(seenKey(userId), updated).apply()
        }
    }

    fun getNextUnseenCelebration(
        context: Context,
        userId: String,
        groups: List<GroupItem>,
        today: LocalDate = LocalDate.now(),
        nowMillis: Long = System.currentTimeMillis()
    ): GroupCelebrationNotice? {
        val seen = getSeenIds(context, userId)
        val allNotices = groups.flatMap { group ->
            // Fix 314: a just-closed week's notice (complete or missed)
            // comes first — it is older than this week's live notices.
            val rollover = evaluateWeeklyTargetRollover(context, userId, group, today, nowMillis)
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
    private const val KEY_WEEK_SNAPSHOT_PREFIX = "week_snapshot_"

    private fun weekSnapshotKey(userId: String, groupId: String): String {
        val safeUser = userId.trim().ifBlank { "default" }
        return "$KEY_WEEK_SNAPSHOT_PREFIX${safeUser}_$groupId"
    }

    // Fix 322 Step 9: Triple now — (week key, week total, last-seen
    // millis). Old 2-part snapshots ("week|total", pre-142) still parse
    // with lastSeen 0, i.e. stale: their week can still yield a COMPLETE
    // (a snapshot at/above target proves completion) but never a MISSED.
    internal fun readWeekSnapshot(context: Context, userId: String, groupId: String): Triple<String, Long, Long>? {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(weekSnapshotKey(userId, groupId), null) ?: return null
        val parts = raw.split("|")
        if (parts.size < 2) return null
        val total = parts[1].toLongOrNull() ?: return null
        val lastSeenMillis = if (parts.size >= 3) parts[2].toLongOrNull() ?: 0L else 0L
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
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(weekSnapshotKey(userId, groupId), "$weekKey|${weekTotal.coerceAtLeast(0L)}|$nowMillis")
            .apply()
    }

    // Fix 322 Step 9: a snapshot is fresh for a MISSED judgement only
    // if this phone last looked at the group on the last weekend
    // (Saturday/Sunday) of the closed week — earlier than that, counts
    // added after the last look could have flipped the outcome. A
    // missing timestamp (pre-142 snapshot) or an unparseable week key
    // is stale.
    private fun isWeekSnapshotFresh(lastSeenMillis: Long, closedWeekKey: String): Boolean {
        if (lastSeenMillis <= 0L) return false
        val weekEnd = isoWeekRangeForKey(closedWeekKey)?.second ?: return false
        val freshFromMillis = weekEnd.minusDays(1)
            .atStartOfDay(java.time.ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli()
        return lastSeenMillis >= freshFromMillis
    }

    private fun evaluateWeeklyTargetRollover(
        context: Context,
        userId: String,
        group: GroupItem,
        today: LocalDate,
        nowMillis: Long
    ): GroupCelebrationNotice? {
        val target = group.weeklyTargetCount ?: return null
        if (target <= 0L || group.type != GroupType.MAIN_DUROOD) return null
        // P2-11: only a WEEK target is judged by closed weeks.
        if (group.targetPeriodKind != GroupPeriodKind.WEEK) return null
        val currentWeekKey = GroupLogic.currentIsoWeekKey(today)
        val currentTotal = group.members.sumOf { it.effectiveWeeklyCount(currentWeekKey) }
        val snapshot = readWeekSnapshot(context, userId, group.id)
        if (snapshot == null) {
            writeWeekSnapshot(context, userId, group.id, currentWeekKey, currentTotal, nowMillis)
            return null
        }
        val (snapWeekKey, snapTotal, snapLastSeenMillis) = snapshot
        if (snapWeekKey == currentWeekKey) {
            // Fix 322 Step 9: record every look, not only a higher total —
            // lastSeen must mean "the phone last looked at this group",
            // or a quiet week (no taps after Wednesday) would look stale
            // and lose its MISSED notice even though the snapshot is the
            // true final total.
            writeWeekSnapshot(context, userId, group.id, currentWeekKey, maxOf(currentTotal, snapTotal), nowMillis)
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
            writeWeekSnapshot(context, userId, group.id, currentWeekKey, currentTotal, nowMillis)
            return null
        }
        if (notice.id in getSeenIds(context, userId)) {
            writeWeekSnapshot(context, userId, group.id, currentWeekKey, currentTotal, nowMillis)
            return null
        }
        return notice
    }

    fun clearUser(context: Context, userId: String) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().remove(seenKey(userId)).apply()
    }

    fun resetForTest(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }
}

object GroupRepository {
    private val groupWriteMutex = Mutex()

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
    private const val KEY_PENDING_RENAME_NAME_PREFIX = "pending_rename_name_"
    private const val KEY_DIRTY_GROUP_SYNC_IDS = "dirty_group_sync_ids"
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
    private const val FIRESTORE_OP_TIMEOUT_MS = 8_000L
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

    private val activeGroupListenersForTest = java.util.concurrent.atomic.AtomicInteger(0)
    private val cloudGroupWritesForTest = java.util.concurrent.atomic.AtomicInteger(0)
    private val singleGroupRefreshesForTest = java.util.concurrent.atomic.AtomicInteger(0)

    fun getLastSharedInviteMessageForTest(): String? = lastSharedInviteMessageForTest
    fun getActiveGroupListenerCountForTest(): Int = activeGroupListenersForTest.get()
    fun getCloudGroupWriteCountForTest(): Int = cloudGroupWritesForTest.get()
    fun getSingleGroupRefreshCountForTest(): Int = singleGroupRefreshesForTest.get()

    private fun readStringSet(context: Context, key: String): MutableSet<String> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return (prefs.getStringSet(key, emptySet()) ?: emptySet()).toMutableSet()
    }

    private fun writeStringSet(context: Context, key: String, values: Set<String>) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putStringSet(key, values)
            .apply()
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
    fun hasPendingGroupOps(context: Context): Boolean {
        if (getDirtyGroupSyncIds(context).isNotEmpty()) return true
        return listOf(
            KEY_PENDING_CREATE_SYNC_IDS, KEY_PENDING_JOIN_SYNC_IDS,
            KEY_PENDING_LEAVE_SYNC_IDS, KEY_PENDING_OWNER_REMOVE_SYNC_IDS,
            KEY_PENDING_DELETE_SYNC_IDS, KEY_PENDING_RENAME_SYNC_IDS,
            KEY_PENDING_WEEKLY_TARGET_SYNC_IDS,
            KEY_PENDING_TARGET_PERIOD_SYNC_IDS, KEY_PENDING_OWNER_SYNC_IDS
        ).any { readStringSet(context, it).isNotEmpty() }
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
        val keys = mutableListOf(
            KEY_PENDING_CREATE_SYNC_IDS, KEY_PENDING_JOIN_SYNC_IDS,
            KEY_PENDING_LEAVE_SYNC_IDS, KEY_PENDING_OWNER_REMOVE_SYNC_IDS,
            KEY_PENDING_RENAME_SYNC_IDS, KEY_PENDING_WEEKLY_TARGET_SYNC_IDS,
            KEY_PENDING_TARGET_PERIOD_SYNC_IDS, KEY_PENDING_OWNER_SYNC_IDS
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
            .remove(KEY_PENDING_RENAME_NAME_PREFIX + groupId)
            .remove(KEY_PENDING_WEEKLY_TARGET_VALUE_PREFIX + groupId)
            .remove(KEY_PENDING_TARGET_PERIOD_VALUE_PREFIX + groupId)
        if (!keepPendingDelete) {
            editor.remove(KEY_PENDING_DELETE_MEMBERS_PREFIX + groupId)
        }
        editor.apply()
    }

    private fun markGroupDeletedLocally(context: Context, groupId: String) {
        if (groupId.isBlank()) return
        updateStringSet(context, KEY_DELETED_GROUP_IDS) { it.add(groupId) }
        updateStringSet(context, KEY_PENDING_CREATE_SYNC_IDS) { it.remove(groupId) }
    }

    private fun clearGroupDeletedLocally(context: Context, groupId: String) {
        if (groupId.isBlank()) return
        updateStringSet(context, KEY_DELETED_GROUP_IDS) { it.remove(groupId) }
    }

    private fun markPendingCreateSync(context: Context, groupId: String, pending: Boolean) {
        if (groupId.isBlank()) return
        updateStringSet(context, KEY_PENDING_CREATE_SYNC_IDS) { set ->
            if (pending) set.add(groupId) else set.remove(groupId)
        }
    }

    private fun markPendingOwnerSync(context: Context, groupId: String, pending: Boolean) {
        if (groupId.isBlank()) return
        updateStringSet(context, KEY_PENDING_OWNER_SYNC_IDS) { set ->
            if (pending) set.add(groupId) else set.remove(groupId)
        }
    }

    // Fix 154 (Round 10 L2-P2-2): the detail screen needs to know an
    // owner change is still unsynced, so the optimistic owner count is
    // labelled pending instead of presented as the cloud truth.
    fun isOwnerSyncPending(context: Context, groupId: String): Boolean {
        if (groupId.isBlank()) return false
        return groupId in readStringSet(context, KEY_PENDING_OWNER_SYNC_IDS)
    }

    private fun markPendingJoinSync(context: Context, groupId: String, pending: Boolean) {
        if (groupId.isBlank()) return
        updateStringSet(context, KEY_PENDING_JOIN_SYNC_IDS) { set ->
            if (pending) set.add(groupId) else set.remove(groupId)
        }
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
        if (groupId.isBlank()) return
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
    private fun pendingOwnerRemoveEntry(groupId: String, targetUserId: String): String =
        if (targetUserId.isBlank()) groupId else "$groupId|$targetUserId"

    private fun markPendingOwnerRemoveSync(context: Context, groupId: String, targetUserId: String, pending: Boolean) {
        if (groupId.isBlank()) return
        val entry = pendingOwnerRemoveEntry(groupId, targetUserId)
        updateStringSet(context, KEY_PENDING_OWNER_REMOVE_SYNC_IDS) { set ->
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
            val parts = entry.split("|", limit = 2)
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

    private fun markPendingDeleteSync(context: Context, groupId: String, pending: Boolean) {
        if (groupId.isBlank()) return
        updateStringSet(context, KEY_PENDING_DELETE_SYNC_IDS) { set ->
            if (pending) set.add(groupId) else set.remove(groupId)
        }
    }

    // Fix 322 Step 11: the member list a pending group delete must clean
    // up — the group is gone locally by retry time, so the retry cannot
    // re-read its members. Persisted with the flag, cleared when the
    // retry lands. Groups deleted before 142 persisted no list, so
    // their retry reads empty and deletes the group doc only.
    private fun markPendingDeleteMembers(context: Context, groupId: String, memberUserIds: List<String>) {
        if (groupId.isBlank()) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (memberUserIds.isEmpty()) {
            prefs.edit().remove(KEY_PENDING_DELETE_MEMBERS_PREFIX + groupId).apply()
        } else {
            prefs.edit().putStringSet(KEY_PENDING_DELETE_MEMBERS_PREFIX + groupId, memberUserIds.toSet()).apply()
        }
    }

    private fun readPendingDeleteMembers(context: Context, groupId: String): List<String> {
        if (groupId.isBlank()) return emptyList()
        return context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getStringSet(KEY_PENDING_DELETE_MEMBERS_PREFIX + groupId, emptySet())
            ?.toList().orEmpty()
    }

    // Fix 322 Step 11: test hooks — the pending-delete flag + member list.
    internal fun getPendingDeleteSyncIdsForTest(context: Context): Set<String> =
        readStringSet(context, KEY_PENDING_DELETE_SYNC_IDS)

    internal fun getPendingDeleteMembersForTest(context: Context, groupId: String): List<String> =
        readPendingDeleteMembers(context, groupId)

    private fun markPendingRenameSync(context: Context, groupId: String, newName: String?, pending: Boolean) {
        if (groupId.isBlank()) return
        updateStringSet(context, KEY_PENDING_RENAME_SYNC_IDS) { set ->
            if (pending) set.add(groupId) else set.remove(groupId)
        }
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (pending) {
            if (!newName.isNullOrBlank()) {
                prefs.edit().putString(KEY_PENDING_RENAME_NAME_PREFIX + groupId, newName).apply()
            }
        } else {
            prefs.edit().remove(KEY_PENDING_RENAME_NAME_PREFIX + groupId).apply()
        }
    }

    private fun readPendingRenameName(context: Context, groupId: String): String? {
        if (groupId.isBlank()) return null
        return context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PENDING_RENAME_NAME_PREFIX + groupId, null)
    }

    // Fix 314: pending weekly-target sync — mirrors the pending-rename
    // pair above. The value is the target (null = remove); stored as a
    // string so "remove" survives (0 = remove, > 0 = the target).
    private fun markPendingWeeklyTargetSync(context: Context, groupId: String, target: Long?, pending: Boolean) {
        if (groupId.isBlank()) return
        updateStringSet(context, KEY_PENDING_WEEKLY_TARGET_SYNC_IDS) { set ->
            if (pending) set.add(groupId) else set.remove(groupId)
        }
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (pending) {
            prefs.edit().putString(KEY_PENDING_WEEKLY_TARGET_VALUE_PREFIX + groupId, (target ?: 0L).toString()).apply()
        } else {
            prefs.edit().remove(KEY_PENDING_WEEKLY_TARGET_VALUE_PREFIX + groupId).apply()
        }
    }

    private fun readPendingWeeklyTarget(context: Context, groupId: String): Long? {
        if (groupId.isBlank()) return null
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PENDING_WEEKLY_TARGET_VALUE_PREFIX + groupId, null) ?: return null
        val value = raw.toLongOrNull() ?: return null
        return value.takeIf { it > 0L }
    }

    // Fix 324 Item 5: pending target-period sync — mirrors the
    // pending-weekly-target pair above. The create path omits the
    // period fields from the cloud payload (the current rules do not
    // whitelist them), so a new group's period lives locally until
    // the rules deploy; this flag carries it to the cloud then. The
    // value survives in prefs (not the registry) so a server merge
    // adopting a newer remote copy cannot lose it — the retry
    // re-applies it on top of the fresh cloud base.
    private fun markPendingTargetPeriodSync(context: Context, groupId: String, kind: GroupPeriodKind?, startDateKey: String, endDateKey: String, pending: Boolean) {
        if (groupId.isBlank()) return
        updateStringSet(context, KEY_PENDING_TARGET_PERIOD_SYNC_IDS) { set ->
            if (pending) set.add(groupId) else set.remove(groupId)
        }
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (pending && kind != null) {
            prefs.edit().putString(KEY_PENDING_TARGET_PERIOD_VALUE_PREFIX + groupId, "${kind.wireValue}|$startDateKey|$endDateKey").apply()
        } else {
            prefs.edit().remove(KEY_PENDING_TARGET_PERIOD_VALUE_PREFIX + groupId).apply()
        }
    }

    private fun readPendingTargetPeriod(context: Context, groupId: String): Triple<GroupPeriodKind, String, String>? {
        if (groupId.isBlank()) return null
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PENDING_TARGET_PERIOD_VALUE_PREFIX + groupId, null) ?: return null
        val parts = raw.split("|")
        if (parts.size != 3) return null
        return Triple(GroupPeriodKind.fromWire(parts[0]), parts[1], parts[2])
    }

    fun markGroupDirtyForSync(context: Context, groupId: String) {
        if (groupId.isBlank()) return
        updateStringSet(context, KEY_DIRTY_GROUP_SYNC_IDS) { it.add(groupId) }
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

    private fun lastSyncedMemberKey(groupId: String, userId: String): String =
        KEY_LAST_SYNCED_MEMBER_PREFIX + groupId + "|" + userId

    // Stored as "lifetime|todayCount|todayDateKey|weeklyCount|weeklyDateKey|updatedAtMillis".
    // The displayName is not stored (deltas never use it).
    private fun readLastSyncedMember(context: Context, groupId: String, userId: String): GroupMemberProgress? {
        if (groupId.isBlank() || userId.isBlank()) return null
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(lastSyncedMemberKey(groupId, userId), null) ?: return null
        val parts = raw.split("|")
        if (parts.size != 6) return null
        val lifetime = parts[0].toLongOrNull() ?: return null
        val today = parts[1].toLongOrNull() ?: return null
        val weekly = parts[3].toLongOrNull() ?: return null
        val updatedAt = parts[5].toLongOrNull() ?: return null
        return GroupMemberProgress(
            userId = userId,
            displayName = "",
            todayCount = today,
            todayDateKey = parts[2],
            lifetimeTotalCount = lifetime,
            weeklyCount = weekly,
            weeklyDateKey = parts[4],
            updatedAtMillis = updatedAt
        )
    }

    // Only ever moves forward in updatedAtMillis: a merge adopting an
    // older server snapshot (late listener) must never drag the baseline
    // back — that would re-send an already-pushed delta and
    // double-count. Callers that advance the baseline from a merge use
    // this same guard.
    private fun writeLastSyncedMemberIfNewer(context: Context, groupId: String, member: GroupMemberProgress) {
        if (groupId.isBlank() || member.userId.isBlank()) return
        val existing = readLastSyncedMember(context, groupId, member.userId)
        if (existing != null && member.updatedAtMillis < existing.updatedAtMillis) return
        val raw = listOf(
            member.lifetimeTotalCount.toString(),
            member.todayCount.toString(),
            member.todayDateKey,
            member.weeklyCount.toString(),
            member.weeklyDateKey,
            member.updatedAtMillis.toString()
        ).joinToString("|")
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(lastSyncedMemberKey(groupId, member.userId), raw)
            .apply()
    }

    private fun clearLastSyncedMember(context: Context, groupId: String, userId: String) {
        if (groupId.isBlank() || userId.isBlank()) return
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(lastSyncedMemberKey(groupId, userId))
            .apply()
    }

    private fun clearLastSyncedMembersForGroup(context: Context, groupId: String) {
        if (groupId.isBlank()) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val prefix = KEY_LAST_SYNCED_MEMBER_PREFIX + groupId + "|"
        val editor = prefs.edit()
        var changed = false
        prefs.all.keys.forEach { key ->
            if (key.startsWith(prefix)) {
                editor.remove(key)
                changed = true
            }
        }
        if (changed) editor.apply()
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
        merged: GroupItem,
        onlyUserId: String? = null
    ) {
        if (local == null) return
        val localByUid = local.members.associateBy { it.userId }
        merged.members.forEach { mergedMember ->
            if (onlyUserId != null && mergedMember.userId != onlyUserId) return@forEach
            val remoteMember = remote.members.firstOrNull { it.userId == mergedMember.userId } ?: return@forEach
            if (mergedMember == remoteMember && mergedMember != localByUid[mergedMember.userId]) {
                writeLastSyncedMemberIfNewer(context, groupId, mergedMember)
            }
        }
    }

    fun getDirtyGroupSyncIds(context: Context): Set<String> {
        return readStringSet(context, KEY_DIRTY_GROUP_SYNC_IDS)
    }

    fun clearGroupDirtyForSync(context: Context, groupId: String) {
        if (groupId.isBlank()) return
        updateStringSet(context, KEY_DIRTY_GROUP_SYNC_IDS) { it.remove(groupId) }
    }

    fun recordFloatingTapForGroupBatchSync(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val next = prefs.getLong(KEY_GROUP_FLOATING_UNSYNCED_TAPS, 0L).coerceAtLeast(0L) + 1L
        return if (next >= GROUP_FLOATING_BATCH_SYNC_THRESHOLD) {
            prefs.edit().putLong(KEY_GROUP_FLOATING_UNSYNCED_TAPS, 0L).apply()
            true
        } else {
            prefs.edit().putLong(KEY_GROUP_FLOATING_UNSYNCED_TAPS, next).apply()
            false
        }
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
        val dirtyIds = getDirtyGroupSyncIds(context).toList()
        // R3-P2-23: only reset the floating batch counter when every dirty
        // id was actually cleared. Resetting on a failed flush meant the next
        // batch-triggered flush needed another 100 taps.
        var allFlushed = true
        dirtyIds.forEach { groupId ->
            val group = getGroupById(context, groupId)
            val isMember = group?.members?.any { it.userId == userId } == true
            if (group == null || !isMember) {
                clearGroupDirtyForSync(context, groupId)
            } else {
                val member = group.members.firstOrNull { it.userId == userId }
                if (member != null) {
                    // Fix 187: route through pushGroupMemberSnapshotToCloud
                    // so the flag clears only when the pushed snapshot is
                    // still current — a tap landing mid-push keeps the
                    // flag (and the batch counter) instead of stranding.
                    when (pushGroupMemberSnapshotToCloud(context, userId, groupId)) {
                        GroupStatsPushOutcome.SYNCED,
                        // Fix 315: removed from the cloud group — the
                        // dirty flag clears (nothing left to push), the
                        // floating batch counter may reset with it.
                        GroupStatsPushOutcome.MEMBER_GONE -> clearGroupDirtyForSync(context, groupId)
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

    private fun readAllGroups(context: Context): MutableMap<String, GroupItem> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_GROUPS_JSON, null).orEmpty()
        if (raw.isBlank()) return linkedMapOf()
        val deleted = readStringSet(context, KEY_DELETED_GROUP_IDS)
        val result = linkedMapOf<String, GroupItem>()
        // R3-P2-20: entries that fail to decode are preserved verbatim (see
        // KEY_GROUPS_JSON_PRESERVED_RAW) instead of being silently dropped —
        // otherwise the next writeAllGroups rewrote the registry from this
        // partial map and permanently deleted those groups.
        val unparseable = mutableListOf<String>()
        runCatching {
            val array = JSONArray(raw)
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i)
                if (obj == null) {
                    array.optString(i)?.takeIf { it.isNotBlank() }?.let { unparseable.add(it) }
                    continue
                }
                val group = decodeGroupJson(obj)
                if (group == null) {
                    unparseable.add(obj.toString())
                    continue
                }
                if (group.id !in deleted) {
                    result[group.id] = group
                }
            }
        }.onFailure { err ->
            // The whole array is corrupt: preserve the entire raw string.
            unparseable.add(raw)
            Log.w(LOG_TAG, "Groups registry JSON is corrupt; preserving it verbatim instead of dropping all groups.", err)
        }
        if (unparseable.isNotEmpty()) {
            val existing = readPreservedRawEntries(context)
            val merged = (existing + unparseable).distinct()
            if (merged != existing) {
                val arr = JSONArray()
                merged.forEach { arr.put(it) }
                prefs.edit().putString(KEY_GROUPS_JSON_PRESERVED_RAW, arr.toString()).apply()
            }
            Log.w(LOG_TAG, "Groups registry has ${unparseable.size} unparseable entries; preserved verbatim, not deleted.")
        }
        return result
    }

    private fun readPreservedRawEntries(context: Context): List<String> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_GROUPS_JSON_PRESERVED_RAW, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    arr.optString(i)?.takeIf { it.isNotBlank() }?.let { add(it) }
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun writeAllGroups(context: Context, groups: Map<String, GroupItem>) {
        val array = JSONArray()
        groups.values
            .sortedByDescending { it.updatedAtMillis }
            .forEach { group ->
                array.put(encodeGroupJson(group))
            }
        // R3-P2-20: re-emit preserved unparseable entries so a write never
        // deletes groups the reader could not decode.
        readPreservedRawEntries(context).forEach { rawEntry ->
            runCatching { array.put(JSONObject(rawEntry)) }
        }
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_GROUPS_JSON, array.toString())
            .apply()
        _groupUpdates.tryEmit(Unit)
    }

    fun getGroupsForUser(context: Context, userId: String): List<GroupItem> {
        if (userId.isBlank()) return emptyList()
        return readAllGroups(context).values
            .filter { group -> group.members.any { it.userId == userId } }
            .sortedByDescending { it.createdAtMillis }
    }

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

    /** This user's group-only days for one group (dateKey -> count). */
    fun readGroupDailyLedgerForGroup(context: Context, groupId: String, userId: String): Map<String, Long> {
        if (groupId.isBlank() || userId.isBlank()) return emptyMap()
        return readGroupDailyLedger(context)[userId]?.get(groupId) ?: emptyMap()
    }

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
        val existing = prefs.getString(KEY_GROUP_LEDGER_SCOPED_SINCE, null)
        if (!existing.isNullOrBlank()) return existing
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
        val todayCount = member.todayCount
        if (todayCount <= 0L) return
        // Registry-lock fix: the ledger RMW must not race a tap's
        // ledger adjust (same prefs JSON) — see registryLock.
        synchronized(registryLock) {
        val ledger = readGroupDailyLedger(context)
        val userLedger = ledger.getOrPut(userId) { linkedMapOf() }
        val days = userLedger.getOrPut(groupId) { linkedMapOf() }
        val existing = days[todayDateKey] ?: 0L
        if (todayCount <= existing) return
        days[todayDateKey] = todayCount
        writeGroupDailyLedger(context, ledger)
        }
    }

    // Shape: userId -> groupId -> dateKey -> count.
    private fun readGroupDailyLedger(context: Context): MutableMap<String, MutableMap<String, MutableMap<String, Long>>> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // Fix 324 Item 1: record the cutover date on first read under
        // the scoped code (see getLedgerScopedSinceDate).
        getLedgerScopedSinceDate(context)
        val raw = prefs.getString(KEY_GROUP_DAILY_LEDGER_JSON, null).orEmpty()
        if (raw.isBlank()) return linkedMapOf()
        val result = linkedMapOf<String, MutableMap<String, MutableMap<String, Long>>>()
        var legacyDetected = false
        runCatching {
            val root = JSONObject(raw)
            val topKeys = root.keys()
            while (topKeys.hasNext()) {
                val topKey = topKeys.next()
                val topObj = root.optJSONObject(topKey) ?: continue
                // New shape: {userId: {groupId: {dateKey: count}}} — a
                // user bucket's values are JSONObjects. Old shape:
                // {groupId: {dateKey: count}} — values are numbers.
                val childKeys = topObj.keys()
                if (!childKeys.hasNext()) continue // empty bucket
                val firstChild = topObj.opt(childKeys.next())
                if (firstChild !is JSONObject) {
                    // Old shape: this whole stored ledger is legacy —
                    // its days cannot be attributed to any user.
                    legacyDetected = true
                    continue
                }
                val groups = linkedMapOf<String, MutableMap<String, Long>>()
                val groupIds = topObj.keys()
                while (groupIds.hasNext()) {
                    val gid = groupIds.next()
                    val daysObj = topObj.optJSONObject(gid) ?: continue
                    val days = linkedMapOf<String, Long>()
                    val dateKeys = daysObj.keys()
                    while (dateKeys.hasNext()) {
                        val dateKey = dateKeys.next()
                        val count = daysObj.optLong(dateKey, 0L)
                        if (count > 0L) days[dateKey] = count
                    }
                    if (days.isNotEmpty()) groups[gid] = days
                }
                if (groups.isNotEmpty()) result[topKey] = groups
            }
        }.onFailure { err ->
            Log.w(LOG_TAG, "Group daily ledger JSON is corrupt; ignoring it (groups registry untouched).", err)
        }
        if (legacyDetected) {
            // Fix 324 Item 1: drop the unscoped ledger (see the header
            // comment). The cutover date recorded above lets the mirror
            // preserve the pre-cutover cloud-doc days until cleanup.
            prefs.edit().remove(KEY_GROUP_DAILY_LEDGER_JSON).apply()
            return linkedMapOf()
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
            .apply()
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
        val ledger = readGroupDailyLedger(context)
        val userLedger = ledger.getOrPut(userId) { linkedMapOf() }
        val days = userLedger.getOrPut(groupId) { linkedMapOf() }
        val updated = (days[dateKey] ?: 0L) + delta
        if (updated > 0L) days[dateKey] = updated else days.remove(dateKey)
        if (days.isEmpty()) userLedger.remove(groupId)
        if (userLedger.isEmpty()) ledger.remove(userId)
        writeGroupDailyLedger(context, ledger)
        return days.toMap()
    }

    /** Drops one user's ledger for one group (leave / local removal) so a later rejoin starts clean. */
    private fun clearGroupDailyLedger(context: Context, groupId: String, userId: String) {
        if (groupId.isBlank() || userId.isBlank()) return
        synchronized(registryLock) {
        val ledger = readGroupDailyLedger(context)
        val userLedger = ledger[userId] ?: return
        if (userLedger.remove(groupId) != null) {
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
            if (group.id in readStringSet(context, KEY_DELETED_GROUP_IDS)) return
            val all = readAllGroups(context)
            all[group.id] = group
            writeAllGroups(context, all)
        }
    }

    fun removeGroupLocally(context: Context, groupId: String) {
        if (groupId.isBlank()) return
        synchronized(registryLock) {
        markGroupDeletedLocally(context, groupId)
        // Fix 188: the group is gone locally — its delta baselines die
        // with it so no stale baseline survives for a later group.
        clearLastSyncedMembersForGroup(context, groupId)
        // Fix 320: same for the group ledger.
        clearGroupDailyLedgerForAllUsers(context, groupId)
        val all = readAllGroups(context)
        if (all.remove(groupId) != null) {
            writeAllGroups(context, all)
        }
        }
    }

    fun upsertRemoteGroupLocally(context: Context, remote: GroupItem, preserveLocalMemberUserId: String? = null): GroupItem {
        // Registry-lock fix: listener / single-refresh merges must not
        // clobber a tap's registry write (or be clobbered by it).
        return synchronized(registryLock) {
        val deleted = readStringSet(context, KEY_DELETED_GROUP_IDS)
        if (remote.id in deleted) return@synchronized remote
        val all = readAllGroups(context)
        // R4-B1 residual: the single-group listener path (unlike the bulk
        // refresh, which skips pending-join groups) merged a newer server
        // copy over the local joiner before their join had synced, dropping
        // them from the group. Preserve local-only members while the join
        // is still pending.
        val preserveLocalOnly = remote.id in readStringSet(context, KEY_PENDING_JOIN_SYNC_IDS)
        // Fix 143 (Round 9 L2-P1-3): same preservation for a pending
        // owner change — the listener/refresh merge must not revert the
        // new owner list before its cloud write lands.
        val preserveLocalOwners = remote.id in readStringSet(context, KEY_PENDING_OWNER_SYNC_IDS)
        val localBefore = all[remote.id]
        // R12-A-P2-1 (Round 13): a member with a pending removal must
        // not be re-adopted from the cloud copy (see
        // mergeRemoteAndLocalGroup).
        val pendingRemovedUserIds = readPendingRemovedUserIdsByGroup(context)[remote.id].orEmpty()
        val merged = mergeRemoteAndLocalGroup(
            localBefore, remote,
            preserveLocalOnlyMembers = preserveLocalOnly,
            preserveLocalOwners = preserveLocalOwners,
            preserveLocalMemberUserId = preserveLocalMemberUserId,
            pendingRemovedUserIds = pendingRemovedUserIds,
            preserveLocalWeeklyTarget = remote.id in readStringSet(context, KEY_PENDING_WEEKLY_TARGET_SYNC_IDS),
            preserveLocalTargetPeriod = remote.id in readStringSet(context, KEY_PENDING_TARGET_PERIOD_SYNC_IDS)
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
        merged
        }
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
        val cleanName = name.trim().take(60)
        if (cleanName.isEmpty()) {
            return Result.failure(IllegalArgumentException("Enter a group name."))
        }
        val cleanZikr = if (type == GroupType.CUSTOM_ZIKR) {
            zikrName?.trim()?.take(60).orEmpty()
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
                return Result.failure(IllegalArgumentException("Enter a weekly target between 1 and 100,000,000."))
            }
            resolvedWeeklyTarget = weeklyTargetCount
            resolvedPeriodKind = targetPeriodKind
            if (targetPeriodKind == GroupPeriodKind.CUSTOM) {
                val start = runCatching { LocalDate.parse(targetPeriodStartDateKey) }.getOrNull()
                val end = runCatching { LocalDate.parse(targetPeriodEndDateKey) }.getOrNull()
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

        val currentGroups = getGroupsForUser(context, creatorUserId)
        if (currentGroups.size >= GroupLogic.MAX_GROUPS_PER_USER) {
            return Result.failure(
                IllegalStateException("You can be in at most ${GroupLogic.MAX_GROUPS_PER_USER} groups. Leave a group first.")
            )
        }
        // P2-13: the local registry can under-count (groups joined on
        // another device / after clear data) — check the cloud union
        // too where feasible. Unavailable cloud = local check stands.
        val cloudGroupIds = fetchCloudGroupIdsForUser(context, creatorUserId)
        if (cloudGroupIds != null &&
            (currentGroups.mapTo(mutableSetOf()) { it.id } + cloudGroupIds).size >=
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
                    inviteCode = GroupLogic.generateInviteCode()
                    while (inviteCode in existingCodes) {
                        inviteCode = GroupLogic.generateInviteCode()
                    }
                }
                is InviteLookupOutcome.Error -> cloudVerified = true
            }
        }

        val cleanMemberName = creatorDisplayName.trim().ifBlank { "Friend" }.take(80)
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
            targetPeriodEndDateKey = resolvedEndKey
        )

        // P2-10: registry segment under registryLock on a fresh read —
        // the allGroups snapshot above predates the cloud code check.
        putGroupInRegistry(context, group)
        markPendingCreateSync(context, group.id, pending = true)
        val pushed = pushGroupToFirestoreBestEffort(context, group)
        if (pushed) {
            markPendingCreateSync(context, group.id, pending = false)
            // Groups sync: publish the invite lookup so the code resolves.
            writeGroupInviteBestEffort(context, group)
        }
        // Fix 324 Item 5: the create payload omits the period fields
        // (the current rules do not whitelist them), so the cloud doc
        // never has the period at creation — the pending-period retry
        // carries it after the rules deploy. The group itself syncs
        // normally meanwhile; only the period field lags. Only when a
        // weekly target was actually set (the dialog always sets one).
        if (type == GroupType.MAIN_DUROOD && resolvedWeeklyTarget != null) {
            markPendingTargetPeriodSync(context, group.id, resolvedPeriodKind, resolvedStartKey, resolvedEndKey, pending = true)
        }
        return Result.success(group)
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
        val code = GroupLogic.extractInviteCodeInput(rawInviteCode)
        if (code.length < 4) {
            return Result.failure(
                GroupJoinException(GroupJoinFailureKind.INVALID_CODE, "Invalid code")
            )
        }

        val allGroups = readAllGroups(context)
        var targetGroup = allGroups.values.firstOrNull {
            GroupLogic.normalizeInviteCode(it.inviteCode) == code
        }
        var foundViaCloud = false

        if (targetGroup == null) {
            when (val lookup = fetchGroupByCodeFromFirestore(context, code)) {
                is InviteLookupOutcome.Found -> {
                    foundViaCloud = true
                    targetGroup = lookup.group
                }
                is InviteLookupOutcome.Error -> {
                    return Result.failure(
                        GroupJoinException(
                            if (lookup.permanent) GroupJoinFailureKind.PERMANENT
                            else GroupJoinFailureKind.TRANSIENT,
                            lookup.message
                        )
                    )
                }
                InviteLookupOutcome.NotFound -> Unit
            }
        }

        if (targetGroup == null) {
            return Result.failure(
                GroupJoinException(GroupJoinFailureKind.INVALID_CODE, "Invalid code")
            )
        }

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
                putGroupInRegistry(context, targetGroup)
                clearGroupDeletedLocally(context, targetGroup.id)
                markPendingJoinSync(context, targetGroup.id, pending = false)
                // R12-A-P3-1 (Round 13): already a member in the
                // cloud — any stale pending removal for this user is
                // superseded.
                clearPendingRemovalSync(context, targetGroup.id, userId)
                return Result.success(targetGroup)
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
            val joinStillPending =
                targetGroup.id in readStringSet(context, KEY_PENDING_JOIN_SYNC_IDS) ||
                    targetGroup.id in readStringSet(context, KEY_PENDING_CREATE_SYNC_IDS)
            when (val lookup = fetchGroupByCodeFromFirestore(context, code)) {
                is InviteLookupOutcome.Found -> {
                    if (lookup.group.members.any { it.userId == userId }) {
                        val preserveMember =
                            if (targetGroup.id in getDirtyGroupSyncIds(context)) userId else null
                        val refreshed = upsertRemoteGroupLocally(
                            context, lookup.group,
                            preserveLocalMemberUserId = preserveMember
                        )
                        clearGroupDeletedLocally(context, targetGroup.id)
                        markPendingJoinSync(context, targetGroup.id, pending = false)
                        clearPendingRemovalSync(context, targetGroup.id, userId)
                        return Result.success(refreshed)
                    }
                    if (joinStillPending) {
                        return Result.success(targetGroup)
                    }
                    // Removed in the cloud: real rejoin below, against
                    // the cloud copy (its member list is the truth).
                    targetGroup = lookup.group
                    foundViaCloud = true
                }
                else -> return Result.success(targetGroup)
            }
        }
        // Max-5 excludes THIS group (P1-4): rejoining a group the
        // local registry already counts must not trip the limit.
        // P2-13: union with the cloud membership where feasible —
        // groups joined on another device count too.
        val localOtherGroupIds = readAllGroups(context).values
            .filter { g -> g.id != targetGroup.id && g.members.any { it.userId == userId } }
            .mapTo(mutableSetOf()) { it.id }
        val cloudOtherGroupIds = fetchCloudGroupIdsForUser(context, userId)
            ?.filterTo(mutableSetOf()) { it != targetGroup.id }
            ?: emptySet()
        if ((localOtherGroupIds + cloudOtherGroupIds).size >= GroupLogic.MAX_GROUPS_PER_USER) {
            return Result.failure(
                GroupJoinException(
                    GroupJoinFailureKind.GROUP_LIMIT,
                    "You can be in at most ${GroupLogic.MAX_GROUPS_PER_USER} groups. Leave a group first."
                )
            )
        }

        val cleanName = displayName.trim().ifBlank { "Friend" }.take(80)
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
        if (cloudResult != null) {
            when (cloudResult) {
                is CloudJoinOutcome.Success -> {
                    putGroupInRegistry(context, cloudResult.group)
                    clearGroupDeletedLocally(context, cloudResult.group.id)
                markPendingJoinSync(context, cloudResult.group.id, pending = false)
                // R12-A-P3-1 (Round 13): the cloud join landed — a
                // stale pending removal for this user is superseded.
                clearPendingRemovalSync(context, cloudResult.group.id, userId)
                // Fix 324 Item 2: join starts with an empty ledger
                // (see the Fix 134 branch above).
                clearGroupDailyLedger(context, cloudResult.group.id, userId)
                return Result.success(cloudResult.group)
                }
                CloudJoinOutcome.GroupNotFound -> {
                    if (foundViaCloud) {
                        // The invite resolved but the group doc is gone
                        // (deleted by its owner): drop the stale local copy.
                        markGroupDeletedLocally(context, targetGroup.id)
                        removeGroupFromRegistry(context, targetGroup.id)
                    } else {
                        // Fix 133 (30 Nov 2026): the group was found in the
                        // phone's local registry but is NOT in the cloud —
                        // it was never uploaded (create push failed or is
                        // still pending). NEVER delete it: that wiped the
                        // creator's only copy. Try once to upload it, then
                        // retry the join; if it still isn't there, fail
                        // cleanly and keep the local copy for next time.
                        if (pushGroupToFirestoreBestEffort(context, targetGroup)) {
                            writeGroupInviteBestEffort(context, targetGroup)
                            val retry = joinMemberInFirestoreTransaction(
                                context = context,
                                groupId = targetGroup.id,
                                member = memberPayload,
                                nowMillis = nowMillis
                            )
                            if (retry is CloudJoinOutcome.Success) {
                                putGroupInRegistry(context, retry.group)
                                clearGroupDeletedLocally(context, retry.group.id)
                                markPendingJoinSync(context, retry.group.id, pending = false)
                                // R12-A-P3-1 (Round 13): the retried
                                // cloud join landed — stale pending
                                // removal for this user is superseded.
                                clearPendingRemovalSync(context, retry.group.id, userId)
                                // Fix 324 Item 2: join starts with an
                                // empty ledger (see the Fix 134 branch).
                                clearGroupDailyLedger(context, retry.group.id, userId)
                                return Result.success(retry.group)
                            }
                        }
                    }
                    return Result.failure(
                        GroupJoinException(GroupJoinFailureKind.INVALID_CODE, "Invalid code")
                    )
                }
                is CloudJoinOutcome.Error -> {
                    if (foundViaCloud) {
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
            serverTotalCount = updatedMembers.sumOf { it.lifetimeTotalCount.coerceAtLeast(0L) },
            updatedAtMillis = maxOf(targetGroup.updatedAtMillis, nowMillis)
        )
        putGroupInRegistry(context, updatedGroup)
        markPendingJoinSync(context, updatedGroup.id, pending = true)
        // R12-A-P3-1 (Round 13): joined locally (cloud add pending —
        // the pending-join retry will land it). A stale pending
        // removal for this user is superseded by the rejoin; clearing
        // it now stops the next refresh removing the user again
        // before the join retry runs.
        clearPendingRemovalSync(context, updatedGroup.id, userId)
        // Fix 324 Item 2: join starts with an empty ledger (see the
        // Fix 134 branch above). The pending-join retry does NOT
        // re-enter this function, so taps made between the local join
        // and the cloud retry are safe.
        clearGroupDailyLedger(context, updatedGroup.id, userId)
        return Result.success(updatedGroup)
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
        val cleanName = newName.trim().take(60)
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

        val nextUpdatedAt = maxOf(nowMillis, group.updatedAtMillis + 1L)
        val renamedLocal = group.copy(
            name = cleanName,
            updatedAtMillis = nextUpdatedAt
        )
        putGroupInRegistry(context, renamedLocal)

        val remoteUpdated = renameGroupInFirestoreTransactionBestEffort(
            context = context,
            groupId = groupId,
            ownerUserId = userId,
            newName = cleanName,
            fallbackGroup = renamedLocal,
            nowMillis = nextUpdatedAt
        )
        if (remoteUpdated != null) {
            putGroupInRegistry(context, remoteUpdated)
            // P1-2: a landed rename supersedes any stale pending rename.
            markPendingRenameSync(context, groupId, null, pending = false)
            return Result.success(remoteUpdated)
        }
        markPendingRenameSync(context, groupId, cleanName, pending = true)
    return Result.success(renamedLocal)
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
        if (targetCount != null && (targetCount < 1L || targetCount > 100_000_000L)) {
            return Result.failure(IllegalArgumentException("Enter a target between 1 and 100,000,000."))
        }
        if (targetPeriodKind == GroupPeriodKind.CUSTOM) {
            val start = runCatching { LocalDate.parse(targetPeriodStartDateKey) }.getOrNull()
            val end = runCatching { LocalDate.parse(targetPeriodEndDateKey) }.getOrNull()
            if (start == null || end == null || start.isAfter(end)) {
                return Result.failure(IllegalArgumentException("Pick a valid start and end date for the custom target."))
            }
        }
        val allGroups = readAllGroups(context)
        val group = allGroups[groupId]
            ?: return Result.failure(IllegalStateException("Group not found."))
        if (!group.isOwner(userId)) {
            return Result.failure(IllegalStateException("Only a group owner can set the weekly target."))
        }
        // Fix 324 Item 6 (G2): custom-zikr groups have no weekly target
        // (G1 ignores the weekly params at creation) — setting one is
        // rejected. Removing one (null) is always allowed, so a stale
        // target on such a group can still be cleared.
        if (group.type != GroupType.MAIN_DUROOD && targetCount != null) {
            return Result.failure(IllegalStateException("Only Durood groups have a weekly target."))
        }
        val periodUnchanged = targetPeriodKind == null ||
            (group.targetPeriodKind == targetPeriodKind &&
                group.targetPeriodStartDateKey == targetPeriodStartDateKey &&
                group.targetPeriodEndDateKey == targetPeriodEndDateKey)
        if (group.weeklyTargetCount == targetCount && periodUnchanged) return Result.success(group)

        val nextUpdatedAt = maxOf(nowMillis, group.updatedAtMillis + 1L)
        val updatedLocal = group.copy(
            weeklyTargetCount = targetCount,
            targetPeriodKind = targetPeriodKind ?: group.targetPeriodKind,
            targetPeriodStartDateKey = if (targetPeriodKind != null) targetPeriodStartDateKey else group.targetPeriodStartDateKey,
            targetPeriodEndDateKey = if (targetPeriodKind != null) targetPeriodEndDateKey else group.targetPeriodEndDateKey,
            updatedAtMillis = nextUpdatedAt
        )
        putGroupInRegistry(context, updatedLocal)

        // Fix 323 Item D: the cloud check is the authority — the local
        // owner list can be stale (owner demoted in the cloud). A cloud
        // rejection rolls the local write back (target + owners); only a
        // transient failure keeps the optimistic local change pending.
        return when (val outcome = setWeeklyTargetInFirestoreTransactionBestEffort(
            context = context,
            groupId = groupId,
            targetCount = targetCount,
            fallbackGroup = updatedLocal,
            nowMillis = nextUpdatedAt,
            targetPeriodKind = targetPeriodKind,
            targetPeriodStartDateKey = targetPeriodStartDateKey,
            targetPeriodEndDateKey = targetPeriodEndDateKey
        )) {
            is OwnerWriteOutcome.Written -> {
                putGroupInRegistry(context, outcome.group)
                // P1-2: a landed target supersedes stale pending flags.
                // The period flag clears only when this write carried
                // the period (kind != null — it is now in the cloud,
                // changed or already equal).
                markPendingWeeklyTargetSync(context, groupId, null, pending = false)
                if (targetPeriodKind != null) {
                    markPendingTargetPeriodSync(context, groupId, null, "", "", pending = false)
                }
                Result.success(outcome.group)
            }
            is OwnerWriteOutcome.NotOwnerInCloud -> {
                // Roll back: restore the cloud copy's target AND period,
                // and correct the stale local owner list. Never mark
                // pending — no retry of this write can ever land.
                rollbackLocalWeeklyTarget(context, groupId, outcome.cloudGroup)
                rollbackLocalTargetPeriod(context, groupId, outcome.cloudGroup)
                markPendingWeeklyTargetSync(context, groupId, null, pending = false)
                markPendingTargetPeriodSync(context, groupId, null, "", "", pending = false)
                correctLocalOwnersFromCloud(context, groupId, outcome.cloudGroup.effectiveOwnerUserIds())
                Result.failure(IllegalStateException("Only a group owner can set the weekly target."))
            }
            is OwnerWriteOutcome.InvalidOwners -> {
                // Never produced by the target transaction; same
                // rollback if it ever is.
                rollbackLocalWeeklyTarget(context, groupId, outcome.cloudGroup)
                rollbackLocalTargetPeriod(context, groupId, outcome.cloudGroup)
                markPendingWeeklyTargetSync(context, groupId, null, pending = false)
                markPendingTargetPeriodSync(context, groupId, null, "", "", pending = false)
                correctLocalOwnersFromCloud(context, groupId, outcome.cloudGroup.effectiveOwnerUserIds())
                Result.failure(IllegalStateException(outcome.reason))
            }
            OwnerWriteOutcome.Failed -> {
                markPendingWeeklyTargetSync(context, groupId, targetCount, pending = true)
                // Fix 324 Item 6: a period change that could not land
                // rides its own pending flag (Item 5 retry) — the local
                // value survives and syncs once the rules deploy.
                if (targetPeriodKind != null) {
                    markPendingTargetPeriodSync(context, groupId, targetPeriodKind, targetPeriodStartDateKey, targetPeriodEndDateKey, pending = true)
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
        targetCount: Long?,
        fallbackGroup: GroupItem,
        nowMillis: Long,
        // Fix 324 Item 6 (G2): the period change, if any. null = the
        // period is not part of this write (amount-only / removal).
        targetPeriodKind: GroupPeriodKind? = null,
        targetPeriodStartDateKey: String = "",
        targetPeriodEndDateKey: String = ""
    ): OwnerWriteOutcome {
        val db = firestoreOrNull(context) ?: return OwnerWriteOutcome.Failed
        val authUser = runCatching { Firebase.auth.currentUser }.getOrNull() ?: return OwnerWriteOutcome.Failed
        if (authUser.uid.isBlank()) return OwnerWriteOutcome.Failed

        cloudGroupWritesForTest.incrementAndGet()
        val docRef = db.collection("groups").document(groupId)
        val notOwnerInCloud = java.util.concurrent.atomic.AtomicBoolean(false)
        val cloudBase = java.util.concurrent.atomic.AtomicReference<GroupItem?>(null)
        val written = runCatching {
            withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                db.runTransaction { tx ->
                    val snap = tx.get(docRef)
                    val base = if (snap.exists()) parseFirestoreGroupDoc(snap.id, snap.data) else return@runTransaction null
                    if (base == null) return@runTransaction null
                    // Owner-only: the requester must be an owner of the
                    // cloud copy (multi-owner, same as the rename guard
                    // but against the owner list, not just the creator).
                    // Fix 323 Item D: record the rejection distinctly —
                    // no retry of this write can ever land.
                    if (authUser.uid !in base.effectiveOwnerUserIds()) {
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
            Log.i(LOG_TAG, "Group $groupId weekly target deferred (${err.message})")
        }.getOrNull()
        if (notOwnerInCloud.get()) {
            val base = cloudBase.get()
            return if (base != null) OwnerWriteOutcome.NotOwnerInCloud(base) else OwnerWriteOutcome.Failed
        }
        return if (written != null) OwnerWriteOutcome.Written(written) else OwnerWriteOutcome.Failed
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
        kind: GroupPeriodKind,
        startDateKey: String,
        endDateKey: String,
        nowMillis: Long = System.currentTimeMillis()
    ): OwnerWriteOutcome {
        val db = firestoreOrNull(context) ?: return OwnerWriteOutcome.Failed
        val authUser = runCatching { Firebase.auth.currentUser }.getOrNull() ?: return OwnerWriteOutcome.Failed
        if (authUser.uid.isBlank()) return OwnerWriteOutcome.Failed

        cloudGroupWritesForTest.incrementAndGet()
        val docRef = db.collection("groups").document(groupId)
        val notOwnerInCloud = java.util.concurrent.atomic.AtomicBoolean(false)
        val cloudBase = java.util.concurrent.atomic.AtomicReference<GroupItem?>(null)
        val written = runCatching {
            withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                db.runTransaction { tx ->
                    val snap = tx.get(docRef)
                    val base = if (snap.exists()) parseFirestoreGroupDoc(snap.id, snap.data) else return@runTransaction null
                    if (base == null) return@runTransaction null
                    if (authUser.uid !in base.effectiveOwnerUserIds()) {
                        notOwnerInCloud.set(true)
                        cloudBase.set(base)
                        return@runTransaction null
                    }
                    val updated = base.copy(
                        creatorUserId = healedCreatorUserId(base),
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
            Log.i(LOG_TAG, "Group $groupId target period deferred (${err.message})")
        }.getOrNull()
        if (notOwnerInCloud.get()) {
            val base = cloudBase.get()
            return if (base != null) OwnerWriteOutcome.NotOwnerInCloud(base) else OwnerWriteOutcome.Failed
        }
        return if (written != null) OwnerWriteOutcome.Written(written) else OwnerWriteOutcome.Failed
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
        val allGroups = readAllGroups(context)
        val existing = allGroups[groupId]
            ?: return Result.failure(IllegalStateException("Group not found"))
        // Multi-owner: any owner can delete (was creator-only).
        if (!existing.isOwner(userId)) {
            return Result.failure(IllegalStateException("Only a group owner can delete this group."))
        }
        deleteGroupNowLocked(context, groupId)
        return Result.success(Unit)
    }

    /**
     * Deletes the group locally without a permission check. Used by
     * deleteGroupLocked (which checks first) and by leaveGroupLocked when
     * the last member leaves, so a group never strands with no members.
     */
    private suspend fun deleteGroupNowLocked(
        context: Context,
        groupId: String,
        // Fix 322 Step 2: delete-account only — the cloud delete is
        // attempted FIRST and local state is untouched on failure, so
        // an aborted account delete loses nothing. Returns whether the
        // cloud delete landed (only meaningful when required).
        requireCloudDelete: Boolean = false
    ): Boolean {
        val allGroups = readAllGroups(context)
        // Groups sync: drop the invite lookup too (best-effort; a stale
        // invite only fails a join with "Invalid code").
        val inviteCode = allGroups[groupId]?.inviteCode.orEmpty()
        // Fix 315 (6 Dec 2026): capture the member list BEFORE the
        // local removal — the cloud delete below also deletes every
        // member's member_history doc for this group (a parent-doc
        // delete never deletes its subcollections, and the last-member
        // leave reaches the cloud through this path, not the removal
        // transaction).
        val memberUserIds = allGroups[groupId]?.members?.map { it.userId } ?: emptyList()
        var cloudDeleted = false
        if (requireCloudDelete) {
            cloudDeleted = deleteGroupInFirestoreBestEffort(context, groupId, memberUserIds)
            if (!cloudDeleted) return false
        }
        markGroupDeletedLocally(context, groupId)
        markPendingDeleteSync(context, groupId, pending = !cloudDeleted)
        // Fix 322 Step 11: persist the member list with the pending flag —
        // the retry cannot re-read it (the group is gone locally), so
        // without this it deleted the group doc only and orphaned every
        // member_history doc. Nothing is persisted when the cloud delete
        // already landed (pending=false).
        markPendingDeleteMembers(context, groupId, if (cloudDeleted) emptyList() else memberUserIds)
        clearGroupDirtyForSync(context, groupId)
        // Fix 188: same baseline cleanup as removeGroupLocally (this
        // path removes the group without going through it).
        clearLastSyncedMembersForGroup(context, groupId)
        // Fix 320: the deleted group's ledger dies with it.
        clearGroupDailyLedgerForAllUsers(context, groupId)
        removeGroupFromRegistry(context, groupId)
        // P1-2: the group is gone — its other pending ops are moot.
        clearPendingGroupOps(context, groupId, keepPendingDelete = true)
        com.example.floating.FloatingCounterManager.onGroupRemovedOrLeft(context, groupId)
        if (!cloudDeleted) {
            // P1-2: a landed cloud delete clears the pending flag (and
            // its member list) at once instead of waiting for a
            // refresh retry to rediscover it.
            if (deleteGroupInFirestoreBestEffort(context, groupId, memberUserIds)) {
                markPendingDeleteSync(context, groupId, pending = false)
                markPendingDeleteMembers(context, groupId, emptyList())
            }
        }
        if (inviteCode.isNotBlank()) deleteGroupInviteBestEffort(context, inviteCode)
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
                IllegalStateException("Group owner group nahi chhor sakta — pehle kisi aur ko owner banao ya group delete karo.")
            )
        }
        val remainingMembers = group.members.filterNot { it.userId == userId }
        if (remainingMembers.isEmpty()) {
            // Last member out — the group ends instead of stranding empty.
            // Fix 322 Step 2: the delete-account path passes
            // requireCloudLeave — the cloud delete is attempted FIRST
            // inside deleteGroupNowLocked and local state is untouched
            // on failure, so an aborted account delete loses nothing.
            val cloudDeleted = deleteGroupNowLocked(context, groupId, requireCloudDelete = requireCloudLeave)
            if (requireCloudLeave && !cloudDeleted) {
                return Result.failure(
                    IllegalStateException("Could not remove you from group ${group.name} — the server did not confirm. Please check your connection and retry delete.")
                )
            }
            return Result.success(null)
        }
        // P1-3: creator slot transfers whenever the creator leaves —
        // even demoted, even with other owners remaining (rules
        // require the incoming creator to be a member).
        val (nextOwners, nextCreator) = resolveOwnersAndCreatorAfterRemoval(
            remainingMembers = remainingMembers,
            currentOwners = group.effectiveOwnerUserIds(),
            currentCreatorUserId = group.creatorUserId,
            removedUserId = userId
        )
        val updatedGroup = group.copy(
            members = remainingMembers,
            creatorUserId = nextCreator,
            ownerUserIds = nextOwners,
            serverTotalCount = remainingMembers.sumOf { it.lifetimeTotalCount.coerceAtLeast(0L) },
            updatedAtMillis = maxOf(nowMillis, group.updatedAtMillis + 1L)
        )
        // Fix 322 Step 2: the delete-account path passes
        // requireCloudLeave — the cloud removal is attempted FIRST
        // (from the cloud base, not local state) and local state is
        // untouched on failure, so an aborted account delete loses
        // nothing: the ledger, baselines and membership all stay.
        if (requireCloudLeave) {
            val cloudRemoved = removeMemberInFirestoreTransactionBestEffort(context, groupId, userId, updatedGroup.updatedAtMillis)
            if (!cloudRemoved) {
                return Result.failure(
                    IllegalStateException("Could not remove you from group ${group.name} — the server did not confirm. Please check your connection and retry delete.")
                )
            }
        }
        putGroupInRegistry(context, updatedGroup)
        clearGroupDirtyForSync(context, groupId)
        // Fix 188: the member is gone from the cloud copy after this
        // leave — drop its delta baseline so a later rejoin starts clean
        // instead of pushing a stale delta.
        clearLastSyncedMember(context, groupId, userId)
        // Fix 320: the leaver's group ledger dies with the leave — a
        // later rejoin starts clean instead of resurrecting old days.
        clearGroupDailyLedger(context, groupId, userId)
        com.example.floating.FloatingCounterManager.onGroupRemovedOrLeft(context, groupId)
        if (requireCloudLeave) {
            // Cloud removal already landed above — clear any stale
            // pending leave for this (group, user) (P1-2).
            markPendingLeaveSync(context, groupId, userId, pending = false)
        } else {
            // Mark pending BEFORE the attempt (crash safety), then
            // P1-2: clear it at once when the cloud removal lands
            // instead of leaving a stale flag for the refresh retry.
            markPendingLeaveSync(context, groupId, userId, pending = true)
            if (removeMemberInFirestoreTransactionBestEffort(context, groupId, userId, updatedGroup.updatedAtMillis)) {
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
        val updatedGroup = group.copy(
            members = remainingMembers,
            creatorUserId = nextCreator,
            ownerUserIds = nextOwners,
            serverTotalCount = remainingMembers.sumOf { it.lifetimeTotalCount.coerceAtLeast(0L) },
            updatedAtMillis = maxOf(nowMillis, group.updatedAtMillis + 1L)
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
        // Fix 188: the member is gone from the cloud copy after this
        // removal — drop their delta baseline so a later rejoin starts clean
        // instead of pushing a stale delta.
        clearLastSyncedMember(context, groupId, targetUserId)
        markPendingOwnerRemoveSync(context, groupId, targetUserId, pending = true)
        // R12-A-P2-1 (Round 13): surface a failed cloud removal
        // instead of reporting success (Fix 141's honest-failure
        // rule, as in addGroupOwner). The local removal stays
        // (optimistic) and the pending flag retries it, but the UI
        // must not announce "removed" while the cloud still has
        // them — the merge guard keeps them out locally until the
        // retry lands.
        val cloudRemoved = removeMemberInFirestoreTransactionBestEffort(context, groupId, targetUserId, updatedGroup.updatedAtMillis)
        if (!cloudRemoved) {
            Log.i(LOG_TAG, "Group $groupId owner-removal of $targetUserId deferred — will retry on refresh")
            return Result.failure(
                IllegalStateException("Removed on this phone — will sync when the connection allows.")
            )
        }
        // P1-2: landed — clear the pending flag at once.
        markPendingOwnerRemoveSync(context, groupId, targetUserId, pending = false)
        return Result.success(updatedGroup)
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
            if (local.effectiveOwnerUserIds().toSet() == cloudOwners.toSet()) return
            all[groupId] = local.copy(ownerUserIds = cloudOwners)
            writeAllGroups(context, all)
        }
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
    private suspend fun fetchCloudGroupIdsForUser(context: Context, userId: String): Set<String>? {
        val db = firestoreOrNull(context) ?: return null
        val authUser = runCatching { Firebase.auth.currentUser }.getOrNull() ?: return null
        if (authUser.uid != userId) return null
        val snap = runCatching {
            withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                db.collection("groups")
                    .whereArrayContains("memberIds", userId)
                    .get()
                    .await()
            }
        }.getOrNull() ?: return null
        return snap.documents.mapTo(mutableSetOf()) { it.id }
    }

    private suspend fun fetchCloudGroup(context: Context, groupId: String): CloudGroupFetch {
        val db = firestoreOrNull(context) ?: return CloudGroupFetch.Failed
        val authUser = runCatching { Firebase.auth.currentUser }.getOrNull()
            ?: return CloudGroupFetch.Failed
        if (authUser.uid.isBlank()) return CloudGroupFetch.Failed
        val doc = runCatching {
            withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                db.collection("groups").document(groupId).get().await()
            }
        }.getOrNull() ?: return CloudGroupFetch.Failed
        if (!doc.exists()) return CloudGroupFetch.Missing
        val parsed = parseFirestoreGroupDoc(doc.id, doc.data)
            ?: return CloudGroupFetch.Failed
        return CloudGroupFetch.Found(parsed)
    }

    private fun rollbackLocalName(context: Context, groupId: String, cloudGroup: GroupItem) {
        synchronized(registryLock) {
            val all = readAllGroups(context)
            val local = all[groupId] ?: return
            if (local.name == cloudGroup.name) return
            all[groupId] = local.copy(name = cloudGroup.name)
            writeAllGroups(context, all)
        }
    }

    private fun rollbackLocalWeeklyTarget(context: Context, groupId: String, cloudGroup: GroupItem) {
        synchronized(registryLock) {
            val all = readAllGroups(context)
            val local = all[groupId] ?: return
            if (local.weeklyTargetCount == cloudGroup.weeklyTargetCount) return
            all[groupId] = local.copy(weeklyTargetCount = cloudGroup.weeklyTargetCount)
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
            val updatedGroup = group.copy(
                ownerUserIds = owners + memberUserId,
                updatedAtMillis = maxOf(nowMillis, group.updatedAtMillis + 1L)
            )
            putGroupInRegistry(context, updatedGroup)
            markGroupDirtyForSync(context, groupId)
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
            when (val outcome = updateGroupOwnersTransactionBestEffort(context, groupId, updatedGroup.ownerUserIds, nowMillis)) {
                is OwnerWriteOutcome.Written -> {
                    // P1-2: landed — clear any stale pending owner flag.
                    markPendingOwnerSync(context, groupId, pending = false)
                }
                is OwnerWriteOutcome.NotOwnerInCloud -> {
                    markPendingOwnerSync(context, groupId, pending = false)
                    correctLocalOwnersFromCloud(context, groupId, outcome.cloudGroup.effectiveOwnerUserIds())
                    return@withLock Result.failure(
                        IllegalStateException("You are no longer an owner of this group on the server — refresh to see the latest owners.")
                    )
                }
                is OwnerWriteOutcome.InvalidOwners -> {
                    // The proposed list is invalid against the cloud
                    // base — void, never pending; local owners are
                    // corrected from the cloud copy.
                    markPendingOwnerSync(context, groupId, pending = false)
                    correctLocalOwnersFromCloud(context, groupId, outcome.cloudGroup.effectiveOwnerUserIds())
                    return@withLock Result.failure(IllegalStateException(outcome.reason))
                }
                OwnerWriteOutcome.Failed -> {
                    markPendingOwnerSync(context, groupId, pending = true)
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
            val updatedGroup = group.copy(
                ownerUserIds = owners.filterNot { it == memberUserId },
                updatedAtMillis = maxOf(nowMillis, group.updatedAtMillis + 1L)
            )
            putGroupInRegistry(context, updatedGroup)
            markGroupDirtyForSync(context, groupId)
            // Groups sync: targeted owner transaction (see addGroupOwner).
            // Fix 141 (Round 9 L2-P1-1): same honest-failure rule as
            // addGroupOwner — a failed cloud write is not a success.
            // Fix 153 (Round 10 L2-P2-1): same permanent-vs-transient
            // split as addGroupOwner — a caller who lost ownership in
            // the cloud must not retry forever behind "will sync".
            when (val outcome = updateGroupOwnersTransactionBestEffort(context, groupId, updatedGroup.ownerUserIds, nowMillis)) {
                is OwnerWriteOutcome.Written -> {
                    // P1-2: landed — clear any stale pending owner flag.
                    markPendingOwnerSync(context, groupId, pending = false)
                }
                is OwnerWriteOutcome.NotOwnerInCloud -> {
                    markPendingOwnerSync(context, groupId, pending = false)
                    correctLocalOwnersFromCloud(context, groupId, outcome.cloudGroup.effectiveOwnerUserIds())
                    return@withLock Result.failure(
                        IllegalStateException("You are no longer an owner of this group on the server — refresh to see the latest owners.")
                    )
                }
                is OwnerWriteOutcome.InvalidOwners -> {
                    markPendingOwnerSync(context, groupId, pending = false)
                    correctLocalOwnersFromCloud(context, groupId, outcome.cloudGroup.effectiveOwnerUserIds())
                    return@withLock Result.failure(IllegalStateException(outcome.reason))
                }
                OwnerWriteOutcome.Failed -> {
                    markPendingOwnerSync(context, groupId, pending = true)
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
        return statsPushMutex.withLock {
            val group = getGroupById(context, groupId) ?: return@withLock GroupStatsPushOutcome.SYNCED
            val member = group.members.firstOrNull { it.userId == userId } ?: return@withLock GroupStatsPushOutcome.SYNCED
            when (val result = upsertMemberStatsTransactionBestEffort(context, group.id, member)) {
                is MemberStatsTxResult.Pushed -> {
                    // Fix 187: only SYNCED when the registry still holds
                    // exactly what the push wrote (or the member/group is
                    // gone, leaving nothing to push). Fix 188: the
                    // comparison is against the merged member the push
                    // wrote (delta-applied), not the pre-push snapshot.
                    val current = getGroupById(context, groupId)?.members?.firstOrNull { it.userId == userId }
                        ?: return@withLock GroupStatsPushOutcome.SYNCED
                    if (current == result.member) GroupStatsPushOutcome.SYNCED else GroupStatsPushOutcome.PUSHED_STALE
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
        if (userId.isBlank() || groupId.isBlank()) return false
        val db = firestoreOrNull(context) ?: return false
        return try {
            val cleanName = displayName.trim().ifBlank { "Friend" }.take(80)
            val daysMap = days.mapValues { it.value.coerceAtLeast(0L) }.filterValues { it > 0L }
            val data = mapOf(
                "userId" to userId,
                "displayName" to cleanName,
                "dailyTarget" to dailyTarget.coerceAtLeast(1),
                "days" to daysMap,
                "updatedAtMillis" to System.currentTimeMillis()
            )
            withTimeout(FIRESTORE_OP_TIMEOUT_MS) {
                db.collection("groups").document(groupId)
                    .collection("member_history").document(userId)
                    .set(data).await()
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    // Fix 313: reads one member's history doc (one doc read). The caller
    // (MainViewModel) checks group membership locally first; the rules
    // enforce it again server-side. Returns failure on any error so the
    // screen can show Retry instead of an empty list.
    suspend fun fetchMemberHistory(
        context: Context,
        groupId: String,
        memberId: String
    ): Result<MemberHistoryDoc> {
        if (groupId.isBlank() || memberId.isBlank()) {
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
            if (!snapshot.exists()) {
                return Result.success(MemberHistoryDoc(userId = memberId))
            }
            val data = snapshot.data.orEmpty()
            val daysRaw = data["days"] as? Map<*, *> ?: emptyMap<String, Any>()
            val days = daysRaw.entries.mapNotNull { (key, value) ->
                val dateKey = key as? String ?: return@mapNotNull null
                val count = (value as? Number)?.toLong() ?: return@mapNotNull null
                dateKey to count.coerceAtLeast(0L)
            }.toMap()
            Result.success(
                MemberHistoryDoc(
                    userId = memberId,
                    displayName = (data["displayName"] as? String).orEmpty(),
                    dailyTarget = (data["dailyTarget"] as? Number)?.toInt() ?: 0,
                    days = days,
                    updatedAtMillis = (data["updatedAtMillis"] as? Number)?.toLong() ?: 0L
                )
            )
        } catch (_: Exception) {
            Result.failure(IllegalStateException("Could not load history. Check your connection and try again."))
        }
    }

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
        weeklyDateKey = existingMember?.weeklyDateKey?.takeIf { it.isNotBlank() }
            ?: currentWeekKey,
        updatedAtMillis = nowMillis,
        joinedAtMillis = existingMember?.joinedAtMillis?.takeIf { it > 0L } ?: nowMillis
    )

    private fun currentWeekKey(today: LocalDate = LocalDate.now()): String {
        val weekFields = WeekFields.ISO
        val week = today.get(weekFields.weekOfWeekBasedYear())
        val year = today.get(weekFields.weekBasedYear())
        return String.format(Locale.US, "%04d-W%02d", year, week)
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
        pushToCloud: Boolean = false
    ): Result<GroupItem> {
        // Fix 322 Step 6: group taps used to do the full-registry JSON
        // parse + serialize, the ledger read/write and the dirty-flag
        // write on the CALLER's thread — the tap handlers run on Main,
        // so every tap did disk I/O on the UI thread. Move all of it to
        // IO; the mutex still serialises taps.
        return withContext(Dispatchers.IO) {
            groupWriteMutex.withLock {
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
        if (delta == 0L) {
            return Result.failure(IllegalArgumentException("Enter an amount greater than 0."))
        }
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
        val cleanName = displayName.trim().ifBlank { "Friend" }.take(80)
        val hasMember = group.members.any { it.userId == userId }
        val resolvedNow = maxOf(group.updatedAtMillis + 1L, nowMillis)
        val newMembers = if (hasMember) {
            group.members.map { member ->
                if (member.userId == userId) {
                    val existingToday = if (member.todayDateKey == todayDateKey) member.todayCount else 0L
                    val newToday = (existingToday + delta).coerceAtLeast(0L)
                    val currentWeekKey = currentWeekKey()
                    val baseWeekly = if (member.weeklyDateKey == currentWeekKey) member.weeklyCount else 0L
                    val newWeekly = (baseWeekly + delta).coerceAtLeast(0L)
                    val newLifetime = (member.lifetimeTotalCount + delta).coerceAtLeast(0L)
                    member.copy(
                        displayName = cleanName,
                        todayCount = newToday,
                        todayDateKey = todayDateKey,
                        lifetimeTotalCount = newLifetime,
                        weeklyCount = newWeekly,
                        weeklyDateKey = currentWeekKey,
                        updatedAtMillis = resolvedNow
                    )
                } else {
                    member
                }
            }
        } else {
            return Result.failure(IllegalStateException("You are not a member of this group."))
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
        adjustGroupDailyLedgerLocked(context, groupId, todayDateKey, delta, userId)
        // Fix 137 (Round 9 L1-P1-1): a group contribution is durably
        // dirty the moment it lands locally — the old code only added it
        // to the ViewModel's in-memory set, which died with the process,
        // so the contribution could never reach the cloud afterwards.
        // The persistent flag is what SyncWorker / the flush paths read.
        markGroupDirtyForSync(context, groupId)
        nextGroup
        }
        com.example.sync.SyncWorker.enqueueWhenOnline(context)
        if (pushToCloud) {
            // Fix 187: clear only when the pushed snapshot is still
            // current — a listener merge landing mid-push keeps the flag.
            if (pushGroupMemberSnapshotToCloud(context, userId, groupId) == GroupStatsPushOutcome.SYNCED) {
                clearGroupDirtyForSync(context, groupId)
            }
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
        pushToCloud: Boolean = false
    ): Result<GroupItem> {
        // Fix 322 Step 6: same Main-thread I/O as adjustMainGroupCount
        // — the custom-zikr tap handler also runs on Main. Move it to IO.
        return withContext(Dispatchers.IO) {
            groupWriteMutex.withLock {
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
        if (delta == 0L) {
            return Result.failure(IllegalArgumentException("Enter an amount greater than 0."))
        }
        // Registry-lock fix: same synchronous segment as
        // adjustMainGroupCountLocked — see registryLock.
        val updatedGroup = synchronized(registryLock) {
        val allGroups = readAllGroups(context)
        val group = allGroups[groupId]
            ?: return Result.failure(IllegalStateException("Group not found."))
        if (group.type != GroupType.CUSTOM_ZIKR) {
            return Result.failure(IllegalStateException("Use in-group + Custom for Main Durood groups."))
        }
        val cleanName = displayName.trim().ifBlank { "Friend" }.take(80)
        // R3-P2-21: a non-member must not be silently auto-added as a member
        // — that bypasses the 5-group cap and the code-only join, unlike
        // adjustMainGroupCount which fails for non-members. Fail the same way.
        if (group.members.none { it.userId == userId }) {
            return Result.failure(IllegalStateException("You are not a member of this group."))
        }
        val newMembers = group.members.map { member ->
            if (member.userId == userId) {
                val existingToday = if (member.todayDateKey == todayDateKey) member.todayCount else 0L
                val currentWeekKey = currentWeekKey()
                val baseWeekly = if (member.weeklyDateKey == currentWeekKey) member.weeklyCount else 0L
                member.copy(
                    displayName = cleanName,
                    todayCount = (existingToday + delta).coerceAtLeast(0L),
                    todayDateKey = todayDateKey,
                    lifetimeTotalCount = (member.lifetimeTotalCount + delta).coerceAtLeast(0L),
                    weeklyCount = (baseWeekly + delta).coerceAtLeast(0L),
                updatedAtMillis = maxOf(group.updatedAtMillis + 1L, nowMillis),
                    weeklyDateKey = currentWeekKey,
                )
            } else {
                member
            }
        }

        val newSum = newMembers.sumOf { it.lifetimeTotalCount.coerceAtLeast(0L) }
        val nextGroup = group.copy(
            members = newMembers,
            serverTotalCount = newSum,
            updatedAtMillis = maxOf(group.updatedAtMillis + 1L, nowMillis)
        )
        allGroups[groupId] = nextGroup
        writeAllGroups(context, allGroups)
        // Fix 137 (Round 9 L1-P1-1): same durable-dirty marking as
        // adjustMainGroupCountLocked — a custom-zikr contribution must
        // survive process death, not just the ViewModel's memory.
        markGroupDirtyForSync(context, groupId)
        nextGroup
        }
        com.example.sync.SyncWorker.enqueueWhenOnline(context)
        if (pushToCloud) {
            // Fix 187: clear only when the pushed snapshot is still
            // current — a listener merge landing mid-push keeps the flag.
            if (pushGroupMemberSnapshotToCloud(context, userId, groupId) == GroupStatsPushOutcome.SYNCED) {
                clearGroupDirtyForSync(context, groupId)
            }
        }
        return Result.success(updatedGroup)
    }

    /**
     * One-shot fetch of a single group document (`groups/{groupId}`) on Group Detail open or manual refresh.
     */
    suspend fun refreshSingleGroupFromServer(context: Context, groupId: String): GroupItem? {
        if (groupId.isBlank()) return getGroupById(context, groupId)
        // Fix R5-S-P3-5 (Round 5): groups cloud sync is off (no groups
        // rule, 0 group docs) — skip the doomed Firestore read and serve
        // the local copy, as every failure path below already does.
        if (!GROUPS_CLOUD_SYNC_ENABLED) return getGroupById(context, groupId)
        singleGroupRefreshesForTest.incrementAndGet()
        val db = firestoreOrNull(context) ?: return getGroupById(context, groupId)
        val authUser = runCatching { Firebase.auth.currentUser }.getOrNull() ?: return getGroupById(context, groupId)
        if (authUser.uid.isBlank()) return getGroupById(context, groupId)

        var readFailed = false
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
            Log.w(LOG_TAG, "Group $groupId server read failed (${code ?: e::class.simpleName})", e)
            null
        }
        if (doc == null) {
            if (!readFailed) {
                Log.w(LOG_TAG, "Group $groupId server read timed out after ${FIRESTORE_OP_TIMEOUT_MS}ms")
            }
            lastGroupReadError = "Couldn't reach the server — showing the saved copy."
            return getGroupById(context, groupId)
        }

        if (!doc.exists()) {
            if (!doc.metadata.isFromCache && groupId !in readStringSet(context, KEY_PENDING_CREATE_SYNC_IDS)) {
                removeGroupLocally(context, groupId)
                return null
            }
            return getGroupById(context, groupId)
        }
        val remote = parseFirestoreGroupDoc(doc.id, doc.data) ?: run {
            // Fix 150 (Round 10 L1-P2-2): an unreadable server doc is a
            // failed read too — say so instead of silently serving local.
            lastGroupReadError = "Could not read the group from the server — showing the saved copy."
            Log.w(LOG_TAG, "Group $groupId server doc could not be parsed; serving local copy.")
            return getGroupById(context, groupId)
        }
        lastGroupReadError = null
        // Fix 188: while this group has unpushed local taps, the merge
        // must not adopt the remote member over them (see
        // mergeRemoteAndLocalGroup). The flush in performOpenGroupRefresh
        // runs before this read, so a group whose push just landed is no
        // longer dirty here and merges normally.
        val preserveMember = if (groupId in getDirtyGroupSyncIds(context)) authUser.uid else null
        return upsertRemoteGroupLocally(context, remote, preserveLocalMemberUserId = preserveMember)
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
        if (groupId.isBlank()) return null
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
                    if (error != null || snapshot == null) {
                        // Fix 150 (Round 10 L1-P2-2): log the listener
                        // error with its Firestore code and surface it —
                        // the old silent return left stale data on screen
                        // with no hint the live feed had died.
                        val message = "Couldn't reach the server — showing the saved copy."
                        Log.w(
                            LOG_TAG,
                            "Group $groupId listener error (${error?.code ?: "no snapshot"})",
                            error
                        )
                        lastGroupReadError = message
                        onError?.invoke(message)
                        return@addSnapshotListener
                    }
                    if (!snapshot.exists()) {
                        if (!snapshot.metadata.isFromCache &&
                            groupId !in readStringSet(context, KEY_PENDING_CREATE_SYNC_IDS)
                        ) {
                            removeGroupLocally(context, groupId)
                            onDeleted?.invoke()
                        }
                        return@addSnapshotListener
                    }
                    val remote = parseFirestoreGroupDoc(snapshot.id, snapshot.data) ?: return@addSnapshotListener
                    lastGroupReadError = null
                    // Fix 188: while this group has unpushed local taps,
                    // the listener merge must not adopt the remote member
                    // over them (see mergeRemoteAndLocalGroup).
                    val preserveMember = if (groupId in getDirtyGroupSyncIds(context)) authUser.uid else null
                    val merged = upsertRemoteGroupLocally(context, remote, preserveLocalMemberUserId = preserveMember)
                    onUpdated(merged)
                }
        }.onFailure { err ->
            // Fix 150 (Round 10 L1-P2-2): an attach that throws (e.g.
            // PERMISSION_DENIED) is a failed live feed too — log it with
            // the Firestore code instead of silently having no listener.
            val code = (err as? FirebaseFirestoreException)?.code
            lastGroupReadError = "Couldn't reach the server — showing the saved copy."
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

    // Retries a pending group join; true means the pending flag can be cleared
    // (Success, or GroupNotFound after removing the local group); false keeps the
    // flag so a transient failure is retried on the next refresh.
    private suspend fun retryPendingJoin(
        context: Context,
        groupId: String,
        member: GroupMemberProgress
    ): Boolean {
        val outcome = joinMemberInFirestoreTransaction(
            context = context,
            groupId = groupId,
            member = member,
            nowMillis = System.currentTimeMillis()
        )
        return when (outcome) {
            is CloudJoinOutcome.Success -> {
                // R12-A-P3-1 (Round 13): the pending join landed in
                // the cloud — a stale pending removal for this user
                // (failed leave, then rejoin) is superseded; without
                // this the next refresh would re-remove them.
                clearPendingRemovalSync(context, groupId, member.userId)
                true
            }
            CloudJoinOutcome.GroupNotFound -> {
                removeGroupLocally(context, groupId)
                true
            }
            // P2-12: a definitively denied join never lands — clear
            // the flag instead of retrying it on every refresh. The
            // local copy stays; the stale-drop in refresh removes it
            // once the cloud copy proves the user is not a member.
            is CloudJoinOutcome.Error -> outcome.permanent
            else -> false
        }
    }

    suspend fun refreshGroupsFromServer(context: Context, userId: String) {
        if (userId.isBlank()) return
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
            return
        }
        val db = firestoreOrNull(context) ?: return
        val authUser = runCatching { Firebase.auth.currentUser }.getOrNull() ?: return
        if (authUser.uid != userId) return

        // Fix 149 (Round 10 L1-P2-1): hub open / login refresh never
        // uploaded contributions — the retries below cover pending
        // create/join/leave/delete/rename/owner only, and no dirty-stats
        // flush ran here at all. Flush persistently-dirty groups FIRST
        // (before the cloud snapshot below merges over the local copy),
        // reusing the durable flush (Fix 137/138): flags clear only on
        // success, so a failed push stays dirty for the next attempt.
        flushDirtyGroupsToCloud(context, userId)

        // Flush any locally created groups whose initial cloud upload hasn't succeeded yet.
        val pendingCreates = readStringSet(context, KEY_PENDING_CREATE_SYNC_IDS).toList()
        if (pendingCreates.isNotEmpty()) {
            val allLocal = readAllGroups(context)
            pendingCreates.forEach { pendingId ->
                val pendingGroup = allLocal[pendingId]
                if (pendingGroup == null) {
                    markPendingCreateSync(context, pendingId, pending = false)
                } else if (pushGroupToFirestoreBestEffort(context, pendingGroup)) {
                    markPendingCreateSync(context, pendingId, pending = false)
                    writeGroupInviteBestEffort(context, pendingGroup)
                }
            }
        }

        // Retry any locally left groups whose cloud removal hasn't succeeded yet.
        // Fix 179: entries are "groupId|uid" — only retry when the uid matches
        // the signed-in user. A stale entry from a deleted/other account must
        // never remove the CURRENT user from a group they belong to. Legacy
        // bare-groupId entries (owner unknown) are dropped with a log.
        val pendingLeaves = readStringSet(context, KEY_PENDING_LEAVE_SYNC_IDS).toList()
        if (pendingLeaves.isNotEmpty()) {
            pendingLeaves.forEach { entry ->
                val parts = entry.split("|", limit = 2)
                if (parts.size < 2) {
                    Log.i(LOG_TAG, "Dropping legacy pending leave without owner: $entry")
                    markPendingLeaveSync(context, entry, "", pending = false)
                    return@forEach
                }
                val pendingGroupId = parts[0]
                val pendingUid = parts[1]
                if (pendingUid != userId) {
                    // Belongs to another (possibly deleted) account — leave it
                    // pending; it can never be retried as this user.
                    return@forEach
                }
                // NEW-5: only clear the flag when the cloud removal actually
                // landed — clearing unconditionally stranded the user as a
                // member server-side after any failed attempt.
                if (removeMemberInFirestoreTransactionBestEffort(context, pendingGroupId, userId, System.currentTimeMillis())) {
                    markPendingLeaveSync(context, pendingGroupId, userId, pending = false)
                }
            }
        }
        // R12-A-P2-1 (Round 13): retry OWNER-removals of OTHER members.
        // These live in their own set (pending_owner_remove_sync_ids),
        // keyed "groupId|targetUid" — NOT the pending-leave set. The
        // pending-leave consumer above only ever retries entries whose
        // uid == the signed-in user (Fix 179 guard: a stale self-leave
        // entry must never remove the current user), so an owner-removal
        // entry (target != remover) sat there forever and the member
        // resurrected on the next merge. Retry here with the ENTRY's
        // uid, exactly as the direct removeGroupMemberLocked call was
        // authorized (rules: groupOwnerRemoveMember requires the caller
        // to be an owner and the removed uid to differ from the caller).
        // Gate on the LOCAL copy still listing the signed-in user as an
        // owner: a different account signing in later must never retry
        // someone else's removal. Clear only when the tx lands.
        val pendingOwnerRemoves = readStringSet(context, KEY_PENDING_OWNER_REMOVE_SYNC_IDS).toList()
        if (pendingOwnerRemoves.isNotEmpty()) {
            val allLocalForOwnerRetry = readAllGroups(context)
            pendingOwnerRemoves.forEach { entry ->
                val parts = entry.split("|", limit = 2)
                if (parts.size < 2) {
                    Log.i(LOG_TAG, "Dropping legacy pending owner-removal without target: $entry")
                    markPendingOwnerRemoveSync(context, entry, "", pending = false)
                    return@forEach
                }
                val pendingGroupId = parts[0]
                val pendingTargetUid = parts[1]
                val localGroup = allLocalForOwnerRetry[pendingGroupId]
                if (localGroup == null) {
                    // Group gone locally (deleted / left) — the removal is moot.
                    markPendingOwnerRemoveSync(context, pendingGroupId, pendingTargetUid, pending = false)
                    return@forEach
                }
                if (!localGroup.isOwner(userId)) {
                    // No longer an owner here — cannot retry as this user.
                    // Keep pending (ownership may come back via merge);
                    // the tx itself would also deny a non-owner.
                    Log.i(LOG_TAG, "Skipping pending owner-removal for $pendingGroupId: signed-in user is no longer an owner")
                    return@forEach
                }
                if (removeMemberInFirestoreTransactionBestEffort(context, pendingGroupId, pendingTargetUid, System.currentTimeMillis())) {
                    markPendingOwnerRemoveSync(context, pendingGroupId, pendingTargetUid, pending = false)
                }
            }
        }
        // Retry any locally deleted groups whose cloud deletion hasn't succeeded yet.
        val pendingDeletes = readStringSet(context, KEY_PENDING_DELETE_SYNC_IDS).toList()
        if (pendingDeletes.isNotEmpty()) {
            pendingDeletes.forEach { pendingId ->
                // NEW-5: only clear the flag when the cloud delete actually
                // landed — clearing unconditionally left the group alive
                // server-side after any failed attempt.
                // Fix 322 Step 11: pass the member list persisted with the
                // flag — without it the retry deleted the group doc only
                // and orphaned every member_history doc (the group is gone
                // locally, so the members cannot be re-read). Groups
                // deleted before 142 persisted no list, so their retry
                // still deletes the group doc only.
                if (deleteGroupInFirestoreBestEffort(context, pendingId, readPendingDeleteMembers(context, pendingId))) {
                    markPendingDeleteSync(context, pendingId, pending = false)
                    markPendingDeleteMembers(context, pendingId, emptyList())
                }
            }
        }
        // Retry any locally renamed groups whose cloud rename hasn't succeeded yet.
    val pendingRenames = readStringSet(context, KEY_PENDING_RENAME_SYNC_IDS).toList()
    if (pendingRenames.isNotEmpty()) {
        val allLocal = readAllGroups(context)
        pendingRenames.forEach { pendingId ->
            val pendingGroup = allLocal[pendingId]
            val pendingName = readPendingRenameName(context, pendingId)?.takeIf { it.isNotBlank() }
                ?: pendingGroup?.name
            if (pendingGroup != null && !pendingGroup.isOwner(userId)) {
                // Demoted: the pending rename is void — roll the
                // optimistic name back to the cloud copy before
                // clearing (same as pending target/period). A
                // transient fetch failure keeps the flag.
                when (val fetch = fetchCloudGroup(context, pendingId)) {
                    is CloudGroupFetch.Found -> {
                        rollbackLocalName(context, pendingId, fetch.group)
                        correctLocalOwnersFromCloud(context, pendingId, fetch.group.effectiveOwnerUserIds())
                        markPendingRenameSync(context, pendingId, null, pending = false)
                    }
                    CloudGroupFetch.Missing ->
                        markPendingRenameSync(context, pendingId, null, pending = false)
                    CloudGroupFetch.Failed -> { /* keep the flag */ }
                }
                return@forEach
            }
            if (pendingGroup == null || pendingName.isNullOrBlank()) {
                markPendingRenameSync(context, pendingId, null, pending = false)
            } else {
                val renamed = renameGroupInFirestoreTransactionBestEffort(
                    context = context,
                    groupId = pendingId,
                    ownerUserId = userId,
                    newName = pendingName,
                    fallbackGroup = pendingGroup,
                    nowMillis = System.currentTimeMillis()
                )
                if (renamed != null) {
                    markPendingRenameSync(context, pendingId, null, pending = false)
                }
            }
        }
    }

    // Fix 314: retry owner-set weekly targets whose cloud write hasn't
    // landed yet — same shape as the pending renames above. The retry
    // re-reads the pending value (null = remove) and only clears the
    // flag when the transaction lands.
    run {
        val pendingTargets = readStringSet(context, KEY_PENDING_WEEKLY_TARGET_SYNC_IDS).toList()
        if (pendingTargets.isNotEmpty()) {
            val allLocal = readAllGroups(context)
            pendingTargets.forEach { pendingId ->
                val pendingGroup = allLocal[pendingId]
                if (pendingGroup == null) {
                    markPendingWeeklyTargetSync(context, pendingId, null, pending = false)
                } else if (!pendingGroup.isOwner(userId)) {
                    // Local owners already corrected: the pending
                    // change is void, but the optimistic target is
                    // still local — roll it back to the cloud copy
                    // before clearing the flag. A transient fetch
                    // failure keeps the flag (retry next refresh); a
                    // missing cloud doc clears it (stale deletion
                    // drops the local copy).
                    when (val fetch = fetchCloudGroup(context, pendingId)) {
                        is CloudGroupFetch.Found -> {
                            rollbackLocalWeeklyTarget(context, pendingId, fetch.group)
                            correctLocalOwnersFromCloud(context, pendingId, fetch.group.effectiveOwnerUserIds())
                            markPendingWeeklyTargetSync(context, pendingId, null, pending = false)
                        }
                        CloudGroupFetch.Missing ->
                            markPendingWeeklyTargetSync(context, pendingId, null, pending = false)
                        CloudGroupFetch.Failed -> { /* keep the flag */ }
                    }
                } else {
                    val pendingTarget = readPendingWeeklyTarget(context, pendingId)
                    when (val outcome = setWeeklyTargetInFirestoreTransactionBestEffort(
                        context = context,
                        groupId = pendingId,
                        targetCount = pendingTarget,
                        fallbackGroup = pendingGroup,
                        nowMillis = System.currentTimeMillis()
                    )) {
                        is OwnerWriteOutcome.Written -> {
                            markPendingWeeklyTargetSync(context, pendingId, null, pending = false)
                        }
                        is OwnerWriteOutcome.NotOwnerInCloud -> {
                            // Fix 323 Item D: the pending change is void —
                            // the caller lost ownership in the cloud. Clear
                            // the flag, correct the stale local owners, and
                            // roll the local target back to the cloud's.
                            markPendingWeeklyTargetSync(context, pendingId, null, pending = false)
                            correctLocalOwnersFromCloud(context, pendingId, outcome.cloudGroup.effectiveOwnerUserIds())
                            rollbackLocalWeeklyTarget(context, pendingId, outcome.cloudGroup)
                        }
                        is OwnerWriteOutcome.InvalidOwners -> {
                            // Never produced by the target transaction;
                            // treat as void the same way if it ever is.
                            markPendingWeeklyTargetSync(context, pendingId, null, pending = false)
                            correctLocalOwnersFromCloud(context, pendingId, outcome.cloudGroup.effectiveOwnerUserIds())
                            rollbackLocalWeeklyTarget(context, pendingId, outcome.cloudGroup)
                        }
                        OwnerWriteOutcome.Failed -> { /* keep the flag; retry on the next refresh */ }
                    }
                }
            }
        }
    }

    // Fix 324 Item 5: retry pending target periods (a new group's
    // period, or a period change that could not land yet) — same
    // shape as the pending weekly targets above. Until the rules
    // deploy the transaction is denied and the flag stays; it lands
    // on the first refresh after the deploy. The pending VALUE lives
    // in prefs, so a server merge adopting a newer remote copy
    // cannot lose it — the retry re-applies it on top of the fresh
    // cloud base.
    run {
        val pendingPeriods = readStringSet(context, KEY_PENDING_TARGET_PERIOD_SYNC_IDS).toList()
        if (pendingPeriods.isNotEmpty()) {
            val allLocal = readAllGroups(context)
            pendingPeriods.forEach { pendingId ->
                val pendingGroup = allLocal[pendingId]
                val pendingPeriod = readPendingTargetPeriod(context, pendingId)
                if (pendingGroup == null || pendingPeriod == null) {
                    markPendingTargetPeriodSync(context, pendingId, null, "", "", pending = false)
                } else if (!pendingGroup.isOwner(userId)) {
                    // Same void-pending rollback as the weekly target
                    // above: roll the optimistic period back to the
                    // cloud copy before clearing; transient fetch
                    // failure keeps the flag.
                    when (val fetch = fetchCloudGroup(context, pendingId)) {
                        is CloudGroupFetch.Found -> {
                            rollbackLocalTargetPeriod(context, pendingId, fetch.group)
                            correctLocalOwnersFromCloud(context, pendingId, fetch.group.effectiveOwnerUserIds())
                            markPendingTargetPeriodSync(context, pendingId, null, "", "", pending = false)
                        }
                        CloudGroupFetch.Missing ->
                            markPendingTargetPeriodSync(context, pendingId, null, "", "", pending = false)
                        CloudGroupFetch.Failed -> { /* keep the flag */ }
                    }
                } else {
                    val (kind, startKey, endKey) = pendingPeriod
                    when (val outcome = pushTargetPeriodInFirestoreTransactionBestEffort(
                        context = context,
                        groupId = pendingId,
                        kind = kind,
                        startDateKey = startKey,
                        endDateKey = endKey,
                        nowMillis = System.currentTimeMillis()
                    )) {
                        is OwnerWriteOutcome.Written -> {
                            markPendingTargetPeriodSync(context, pendingId, null, "", "", pending = false)
                        }
                        is OwnerWriteOutcome.NotOwnerInCloud -> {
                            // Fix 326 F3: the period change is void —
                            // the caller lost ownership in the cloud.
                            // Clear the flag, correct the stale local
                            // owners, and roll the local period back to
                            // the cloud's — exactly like the pending
                            // weekly-target amount retry does. (The old
                            // comment claimed "the next refresh merges
                            // the cloud's period", but the merge only
                            // adopts a remote period when its
                            // updatedAtMillis is >= the local one, and
                            // the optimistic write always bumps the
                            // local timestamp — so the voided period
                            // would stay on screen until some later
                            // cloud-newer event.)
                            markPendingTargetPeriodSync(context, pendingId, null, "", "", pending = false)
                            correctLocalOwnersFromCloud(context, pendingId, outcome.cloudGroup.effectiveOwnerUserIds())
                            rollbackLocalTargetPeriod(context, pendingId, outcome.cloudGroup)
                        }
                        is OwnerWriteOutcome.InvalidOwners -> {
                            // Never produced by the period transaction;
                            // treat as void the same way if it ever is.
                            markPendingTargetPeriodSync(context, pendingId, null, "", "", pending = false)
                            correctLocalOwnersFromCloud(context, pendingId, outcome.cloudGroup.effectiveOwnerUserIds())
                            rollbackLocalTargetPeriod(context, pendingId, outcome.cloudGroup)
                        }
                        OwnerWriteOutcome.Failed -> { /* keep the flag; retry on the next refresh */ }
                    }
                }
            }
        }
    }

        // Groups sync: retry owner changes whose cloud write hasn't landed
        // yet. If the group is still pending creation, the create upload
        // carries the new owners — clear the flag instead of retrying.
        val pendingOwners = readStringSet(context, KEY_PENDING_OWNER_SYNC_IDS).toList()
        if (pendingOwners.isNotEmpty()) {
            val allLocal = readAllGroups(context)
            val pendingCreatesNow = readStringSet(context, KEY_PENDING_CREATE_SYNC_IDS)
            pendingOwners.forEach { pendingId ->
                val pendingGroup = allLocal[pendingId]
                if (pendingGroup == null || pendingId in pendingCreatesNow) {
                    markPendingOwnerSync(context, pendingId, pending = false)
                } else {
                    // Fix 143 (Round 9 L2-P1-3): never clear the flag on a
                    // retry that wrote the pre-change list — the old code
                    // cleared on any non-null tx result, so a retry that
                    // ran after the merge had reverted the local owners
                    // "succeeded" as a no-op and destroyed the intent.
                    // (The merge guard above keeps the local list intact
                    // while the flag is set; this check is the second
                    // lock: the written list must equal the pending list.)
                    when (val outcome = updateGroupOwnersTransactionBestEffort(context, pendingId, pendingGroup.effectiveOwnerUserIds(), System.currentTimeMillis())) {
                        is OwnerWriteOutcome.Written -> {
                            if (outcome.group.effectiveOwnerUserIds().toSet() == pendingGroup.effectiveOwnerUserIds().toSet()) {
                                markPendingOwnerSync(context, pendingId, pending = false)
                            }
                        }
                        // Fix 153 (Round 10 L2-P2-1): the caller lost
                        // ownership in the cloud — the pending change is
                        // void, not retryable. Clear the flag (the bulk
                        // merge below then picks up the cloud list) and
                        // correct the stale local owners now.
                        is OwnerWriteOutcome.NotOwnerInCloud -> {
                            markPendingOwnerSync(context, pendingId, pending = false)
                            correctLocalOwnersFromCloud(context, pendingId, outcome.cloudGroup.effectiveOwnerUserIds())
                        }
                        is OwnerWriteOutcome.InvalidOwners -> {
                            // The pending list can never land against
                            // the cloud base — clear the flag and
                            // correct the local owners instead of
                            // retrying it forever.
                            markPendingOwnerSync(context, pendingId, pending = false)
                            correctLocalOwnersFromCloud(context, pendingId, outcome.cloudGroup.effectiveOwnerUserIds())
                        }
                        OwnerWriteOutcome.Failed -> { /* keep the flag; retry on the next refresh */ }
                    }
                }
            }
        }

    // Retry any locally joined groups whose cloud member add hasn't succeeded yet.
        val pendingJoinIds = readStringSet(context, KEY_PENDING_JOIN_SYNC_IDS).toList()
        if (pendingJoinIds.isNotEmpty()) {
            val allLocal = readAllGroups(context)
            pendingJoinIds.forEach { pendingId ->
                val pendingGroup = allLocal[pendingId]
                val pendingMember = pendingGroup?.members?.firstOrNull { it.userId == userId }
                if (pendingMember == null) {
                    markPendingJoinSync(context, pendingId, pending = false)
                } else if (retryPendingJoin(context, pendingId, pendingMember)) {
                    markPendingJoinSync(context, pendingId, pending = false)
                }
            }
        }
        val snap = runCatching {
            withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                db.collection("groups")
                    .whereArrayContains("memberIds", userId)
                    .get()
                    .await()
            }
        }.getOrNull() ?: run {
            // Fix 190 (Lane C audit, 1 Dec 2026): the hub refresh used to
            // die silently here (timeout / offline / denied) — the hub
            // kept showing the saved copy with no hint it was stale,
            // while the detail screen has surfaced read failures since
            // Fix 150. Record it the same way so the hub banner can say
            // so; the pending retries above already ran.
            lastGroupReadError = "Couldn't reach the server — showing the saved copy."
            Log.w(LOG_TAG, "Groups refresh query failed for $userId; serving local copy.")
            return
        }

        // Registry-lock fix (15 Dec 2026): the merge read-modify-write
        // runs under registryLock so a tap (or listener merge) cannot
        // interleave and be clobbered by this stale snapshot. The
        // stale-group cloud checks below are network calls, so they
        // run OUTSIDE the lock; their deletions are then applied to a
        // freshly re-read registry under the lock again.
        val staleLocalGroups = synchronized(registryLock) {
            val all = readAllGroups(context)
            val deletedIds = readStringSet(context, KEY_DELETED_GROUP_IDS)
            val remainingPendingCreates = readStringSet(context, KEY_PENDING_CREATE_SYNC_IDS)
            val pendingJoins = readStringSet(context, KEY_PENDING_JOIN_SYNC_IDS)
            // Fix 143 (Round 9 L2-P1-3): the bulk merge below needs the
            // pending-owner set too.
            val pendingOwnerIds = readStringSet(context, KEY_PENDING_OWNER_SYNC_IDS)
            // R12-A-P2-1 (Round 13): the bulk merge below needs the
            // pending-removal map too (same direct-merge caveat as the
            // pending-owner guard above).
            val pendingRemovedByGroup = readPendingRemovedUserIdsByGroup(context)
            val pendingDeleteIds = readStringSet(context, KEY_PENDING_DELETE_SYNC_IDS)
            val pendingTargetIds = readStringSet(context, KEY_PENDING_WEEKLY_TARGET_SYNC_IDS)
            val pendingPeriodIds = readStringSet(context, KEY_PENDING_TARGET_PERIOD_SYNC_IDS)
            val remoteIds = hashSetOf<String>()
            var changed = false
            // Fix 188: read after the flush at the top of this
            // function — a group whose push just landed is no longer
            // dirty, so its member merges normally below.
            val dirtyAfterFlush = getDirtyGroupSyncIds(context)

            snap.documents.forEach { doc ->
                remoteIds.add(doc.id)
                val remote = parseFirestoreGroupDoc(doc.id, doc.data) ?: return@forEach
                if (doc.id in deletedIds) {
                    // P2-8: a locally-deleted marker must not PERMANENTLY
                    // block return. If the cloud still lists this user
                    // and no delete is pending (the marker is a stale
                    // leftover of a drop/leave), the user is back —
                    // clear the marker and merge normally. A pending
                    // delete still wins (the group is on its way out).
                    if (doc.id in pendingDeleteIds ||
                        remote.members.none { it.userId == userId }
                    ) {
                        return@forEach
                    }
                    clearGroupDeletedLocally(context, doc.id)
                }
                if (remote.id in pendingJoins) return@forEach
                val local = all[remote.id]
                // Fix 143 (Round 9 L2-P1-3): the bulk refresh merges
                // directly (not via upsertRemoteGroupLocally), so the
                // pending-owner guard must be passed here too.
                // Fix 188: same direct-merge caveat for the
                // pending-taps guard — a dirty group's local member
                // must survive the merge (see mergeRemoteAndLocalGroup).
                val merged = mergeRemoteAndLocalGroup(
                    local,
                    remote,
                    preserveLocalOwners = remote.id in pendingOwnerIds,
                    preserveLocalMemberUserId = if (remote.id in dirtyAfterFlush) userId else null,
                    pendingRemovedUserIds = pendingRemovedByGroup[remote.id].orEmpty(),
                    preserveLocalWeeklyTarget = remote.id in pendingTargetIds,
                    preserveLocalTargetPeriod = remote.id in pendingPeriodIds
                )
                // Fix 188: the bulk merge bypasses
                // upsertRemoteGroupLocally, so advance the baseline
                // for an adopted member here (same rule — only the
                // current user's member is ever pushed from this phone).
                advanceBaselinesForAdoptedMembers(context, remote.id, local, remote, merged, onlyUserId = userId)
                if (merged != local) {
                    all[remote.id] = merged
                    changed = true
                }
            }
            if (changed) {
                writeAllGroups(context, all)
            }
            // Round 1 P2-2: stale deletion is gated on
            // GROUPS_CLOUD_SYNC_ENABLED. With groups local-only, a
            // server snapshot that does not contain a local group
            // proves nothing — the group was never uploaded, not
            // deleted elsewhere. Deleting here would wipe the user's
            // groups the first time a groups read succeeds with an
            // empty result.
            if (GROUPS_CLOUD_SYNC_ENABLED && !snap.metadata.isFromCache) {
                all.values
                    .filter { g ->
                        g.members.any { it.userId == userId } &&
                            g.id !in remoteIds &&
                            g.id !in remainingPendingCreates &&
                            g.id !in pendingJoins
                    }
                    .associateBy { it.id }
            } else {
                emptyMap()
            }
        }

        if (staleLocalGroups.isNotEmpty()) {
            val confirmedStaleIds = mutableListOf<String>()
            staleLocalGroups.forEach { (staleId, localGroup) ->
                // Groups sync migration (30 Nov 2026): a local group
                // absent from the server snapshot is either never
                // uploaded (created while sync was off — its pending
                // flag was cleared by Fixes 115/120) or left on
                // another device. Distinguish by reading the cloud
                // doc by id: missing -> upload it now; present
                // without this user -> left elsewhere, drop it
                // locally. An unreadable check (offline/timeout)
                // keeps the local copy for next time — never delete
                // on an unknown.
                val cloudSnap = runCatching {
                    withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                        db.collection("groups").document(staleId).get().await()
                    }
                }.getOrNull()
                when {
                    cloudSnap == null -> Unit
                    !cloudSnap.exists() -> {
                        if (pushGroupToFirestoreBestEffort(context, localGroup)) {
                            writeGroupInviteBestEffort(context, localGroup)
                        }
                    }
                    else -> {
                        val remote = parseFirestoreGroupDoc(cloudSnap.id, cloudSnap.data)
                        // An unparseable doc proves nothing — never drop
                        // the local copy on it (same rule as offline).
                        if (remote != null && remote.members.none { it.userId == userId }) {
                            confirmedStaleIds.add(staleId)
                        }
                    }
                }
            }
            if (confirmedStaleIds.isNotEmpty()) {
                // P2-8: a stale drop (left/removed elsewhere) cleans
                // ALL local state for the group — ledger, baselines,
                // dirty flag, pending ops — and does NOT mark it
                // deleted: that marker permanently blocked the group
                // returning (rejoin on another device never merged
                // back). The cloud doc without this user is proof
                // enough; if they rejoin, the group merges back in.
                confirmedStaleIds.forEach { staleId ->
                    clearGroupDeletedLocally(context, staleId)
                    clearGroupDirtyForSync(context, staleId)
                    clearLastSyncedMembersForGroup(context, staleId)
                    clearGroupDailyLedgerForAllUsers(context, staleId)
                    clearPendingGroupOps(context, staleId)
                    removeGroupFromRegistry(context, staleId)
                    com.example.floating.FloatingCounterManager
                        .onGroupRemovedOrLeft(context, staleId)
                }
            }
        }
    }

    suspend fun launchMergedWhatsAppInvite(
        context: Context,
        group: GroupItem
    ) {
        val message = GroupLogic.buildMergedWhatsAppInviteMessage(group = group)
        lastSharedInviteMessageForTest = message
        withContext(Dispatchers.Main) {
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, message)
                putExtra(Intent.EXTRA_SUBJECT, "Join ${group.name} on 1 Crore")
            }
            val whatsappInstalled = runCatching {
                context.packageManager.getPackageInfo("com.whatsapp", 0)
                true
            }.getOrDefault(false)

            if (whatsappInstalled) {
                val waIntent = Intent(sendIntent).apply {
                    `package` = "com.whatsapp"
                    if (context !is android.app.Activity) {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                }
                val launchedWa = runCatching {
                    context.startActivity(waIntent)
                    true
                }.getOrDefault(false)
                if (launchedWa) return@withContext
            }

            runCatching {
                val chooser = Intent.createChooser(sendIntent, "Invite via WhatsApp").apply {
                    if (context !is android.app.Activity) {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                }
                context.startActivity(chooser)
            }
        }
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

    private suspend fun fetchGroupByCodeFromFirestore(
        context: Context,
        inviteCode: String
    ): InviteLookupOutcome {
        val unavailable = InviteLookupOutcome.Error(
            "Couldn't check invite code right now. Check internet and try again."
        )
        val db = firestoreOrNull(context) ?: return unavailable
        val authUser = runCatching { Firebase.auth.currentUser }.getOrNull() ?: return unavailable
        if (authUser.uid.isBlank()) return unavailable

        val outcome = runCatching {
            withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                // Groups sync (30 Nov 2026): resolve the code through the
                // group_invites lookup — never a groups query (the groups
                // list rule is member-only, so whereEqualTo("inviteCode")
                // is denied by design). Then read the group doc by id.
                val code = GroupLogic.normalizeInviteCode(inviteCode)
                val inviteSnap = db.collection("group_invites").document(code).get().await()
                val groupId = inviteSnap.getString("groupId").orEmpty()
                if (groupId.isBlank()) return@withTimeoutOrNull InviteLookupOutcome.NotFound
                val doc = db.collection("groups").document(groupId).get().await()
                if (!doc.exists()) return@withTimeoutOrNull InviteLookupOutcome.NotFound
                val parsed = parseFirestoreGroupDoc(doc.id, doc.data)
                    // Unparseable != not found: never call a real code
                    // invalid because its doc could not be read.
                    ?: return@withTimeoutOrNull InviteLookupOutcome.Error(
                        "Couldn't check invite code right now. Check internet and try again."
                    )
                // P3 invite collision: the invite doc must point at a
                // group whose OWN inviteCode is this code. A stale /
                // collided invite doc pointing elsewhere must never
                // join the user into the wrong group.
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

        cloudGroupWritesForTest.incrementAndGet()
        val docRef = db.collection("groups").document(groupId)
        val result = runCatching {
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
                    val updatedMembers = base.members.plus(member)
                    val updated = base.copy(
                        members = updatedMembers,
                        serverTotalCount = updatedMembers.sumOf { it.lifetimeTotalCount.coerceAtLeast(0L) },
                        updatedAtMillis = maxOf(base.updatedAtMillis, nowMillis)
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
                val permanent = (err as? FirebaseFirestoreException)?.code ==
                    FirebaseFirestoreException.Code.PERMISSION_DENIED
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
    private suspend fun writeGroupInviteBestEffort(
        context: Context,
        group: GroupItem
    ): Boolean {
        if (!GROUPS_CLOUD_SYNC_ENABLED) return false
        val db = firestoreOrNull(context) ?: return false
        val authUser = runCatching { Firebase.auth.currentUser }.getOrNull() ?: return false
        if (authUser.uid.isBlank()) return false
        val code = GroupLogic.normalizeInviteCode(group.inviteCode)
        if (code.length != 6) return false
        return runCatching {
            withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                // P3 invite collision: never overwrite another group's
                // invite doc (rules deny update anyway, but the check
                // keeps the failure explicit and the other group's
                // code working). Same group = already published.
                val existing = db.collection("group_invites").document(code).get().await()
                val existingGroupId = existing.getString("groupId").orEmpty()
                if (existing.exists() && existingGroupId.isNotBlank()) {
                    if (existingGroupId != group.id) {
                        Log.w(LOG_TAG, "Invite $code already belongs to group $existingGroupId — not overwriting for ${group.id}")
                    }
                    return@withTimeoutOrNull existingGroupId == group.id
                }
                db.collection("group_invites").document(code)
                    .set(mapOf("groupId" to group.id, "creatorUserId" to group.creatorUserId))
                    .await()
                true
            } ?: false
        }.onFailure { err ->
            Log.i(LOG_TAG, "Group ${group.id} invite lookup deferred (${err.message})")
        }.getOrDefault(false)
    }

    private suspend fun deleteGroupInviteBestEffort(
        context: Context,
        inviteCode: String
    ): Boolean {
        if (!GROUPS_CLOUD_SYNC_ENABLED) return false
        val db = firestoreOrNull(context) ?: return false
        val authUser = runCatching { Firebase.auth.currentUser }.getOrNull() ?: return false
        if (authUser.uid.isBlank()) return false
        val code = GroupLogic.normalizeInviteCode(inviteCode)
        if (code.length != 6) return false
        return runCatching {
            withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                db.collection("group_invites").document(code).delete().await()
                true
            } ?: false
        }.onFailure { err ->
            Log.i(LOG_TAG, "Group invite $code delete deferred (${err.message})")
        }.getOrDefault(false)
    }

    private suspend fun pushGroupToFirestoreBestEffort(
        context: Context,
        group: GroupItem
    ): Boolean {
        // Fix R5-S-P3-5 (Round 5): groups cloud sync is off — skip the
        // doomed write; callers already treat false as "saved locally,
        // cloud sync deferred".
        if (!GROUPS_CLOUD_SYNC_ENABLED) return false
        val db = firestoreOrNull(context) ?: return false
        val authUser = runCatching { Firebase.auth.currentUser }.getOrNull() ?: return false
        if (authUser.uid.isBlank()) return false

        cloudGroupWritesForTest.incrementAndGet()
        suspend fun attempt(includePeriod: Boolean?): Boolean = runCatching {
            withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                db.collection("groups")
                    .document(group.id)
                    .set(toFirestoreMap(group, includeTargetPeriodKind = includePeriod))
                    .await()
                true
            } ?: false
        }.onFailure { err ->
            Log.i(LOG_TAG, "Group ${group.id} saved locally (cloud sync deferred: ${err.message})")
        }.getOrDefault(false)
        if (attempt(null)) return true
        // P2-11 deploy safety: until the period-whitelisting rules
        // deploy, a create carrying period keys is denied outright —
        // retry once without them so the group itself still syncs
        // (the pending-period flag carries the period after deploy).
        val hasPeriod = group.targetPeriodKind != GroupPeriodKind.WEEK ||
            group.targetPeriodStartDateKey.isNotBlank() ||
            group.targetPeriodEndDateKey.isNotBlank()
        return hasPeriod && attempt(false)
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
    private sealed interface OwnerWriteOutcome {
        data class Written(val group: GroupItem) : OwnerWriteOutcome
        data class NotOwnerInCloud(val cloudGroup: GroupItem) : OwnerWriteOutcome
        // Adversarial trace fix (15 Dec 2026): the proposed owner list
        // itself is invalid against the cloud base (empty, over
        // MAX_GROUP_OWNERS, duplicates, or a non-member). Distinct
        // from Failed: no retry of this list can ever land, so
        // callers clear the pending flag and correct local owners
        // from the cloud copy instead of retrying forever.
        data class InvalidOwners(val cloudGroup: GroupItem, val reason: String) : OwnerWriteOutcome
        data object Failed : OwnerWriteOutcome
    }

    /**
     * Why [proposedOwnerUserIds] cannot be written over [base], or
     * null when it can. Checked INSIDE the owner transaction against
     * the fresh cloud base — the local checks in add/remove owner run
     * against a possibly stale local copy (a member removed in the
     * cloud, or owners added on another phone, would otherwise be
     * written straight over the cloud list).
     */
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
        ownerUserIds: List<String>,
        nowMillis: Long
    ): OwnerWriteOutcome {
        if (!GROUPS_CLOUD_SYNC_ENABLED) return OwnerWriteOutcome.Failed
        val db = firestoreOrNull(context) ?: return OwnerWriteOutcome.Failed
        val authUser = runCatching { Firebase.auth.currentUser }.getOrNull() ?: return OwnerWriteOutcome.Failed
        if (authUser.uid.isBlank()) return OwnerWriteOutcome.Failed

        cloudGroupWritesForTest.incrementAndGet()
        val docRef = db.collection("groups").document(groupId)
        val notOwnerInCloud = java.util.concurrent.atomic.AtomicBoolean(false)
        val invalidOwnersReason = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val cloudBase = java.util.concurrent.atomic.AtomicReference<GroupItem?>(null)
        val written = runCatching {
            withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                db.runTransaction { tx ->
                    val snap = tx.get(docRef)
                    val base = if (snap.exists()) parseFirestoreGroupDoc(snap.id, snap.data) else return@runTransaction null
                    if (base == null) return@runTransaction null
                    // Fix 153 (Round 10 L2-P2-1): the caller lost
                    // ownership in the cloud (another owner demoted them,
                    // or a wipe reverted the list) — no retry of this
                    // write can ever land. Signal it distinctly instead
                    // of a bare null.
                    if (authUser.uid !in base.effectiveOwnerUserIds()) {
                        notOwnerInCloud.set(true)
                        cloudBase.set(base)
                        return@runTransaction null
                    }
                    // Adversarial trace fix: re-validate the proposed
                    // list against the fresh cloud base (size cap,
                    // owners subset of members, no duplicates/empty)
                    // — local validation saw a possibly stale copy.
                    val invalidReason = validateProposedOwners(base, ownerUserIds, authUser.uid)
                    if (invalidReason != null) {
                        invalidOwnersReason.set(invalidReason)
                        cloudBase.set(base)
                        return@runTransaction null
                    }
                    val updated = base.copy(
                        creatorUserId = healedCreatorUserId(base),
                        ownerUserIds = ownerUserIds.filter { it.isNotBlank() }.distinct(),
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
            Log.w(LOG_TAG, "Group $groupId owner update failed (${code ?: err.message})", err)
        }.getOrNull()
        if (notOwnerInCloud.get()) {
            val base = cloudBase.get()
            return if (base != null) OwnerWriteOutcome.NotOwnerInCloud(base) else OwnerWriteOutcome.Failed
        }
        val invalidReason = invalidOwnersReason.get()
        if (invalidReason != null) {
            val base = cloudBase.get()
            return if (base != null) {
                OwnerWriteOutcome.InvalidOwners(base, invalidReason)
            } else {
                OwnerWriteOutcome.Failed
            }
        }
        return if (written != null) OwnerWriteOutcome.Written(written) else OwnerWriteOutcome.Failed
    }

    private suspend fun renameGroupInFirestoreTransactionBestEffort(
        context: Context,
        groupId: String,
        ownerUserId: String,
        newName: String,
        fallbackGroup: GroupItem,
        nowMillis: Long
    ): GroupItem? {
        val db = firestoreOrNull(context) ?: return null
        val authUser = runCatching { Firebase.auth.currentUser }.getOrNull() ?: return null
        if (authUser.uid.isBlank()) return null

        cloudGroupWritesForTest.incrementAndGet()
        val docRef = db.collection("groups").document(groupId)
        return runCatching {
            withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                db.runTransaction { tx ->
                    val snap = tx.get(docRef)
                    val base = if (snap.exists()) parseFirestoreGroupDoc(snap.id, snap.data) else return@runTransaction null
                    if (base == null) return@runTransaction null
                    // P3: rename authority is OWNERSHIP (any owner),
                    // not creatorship — the old creator check denied
                    // every non-creator owner's rename forever.
                    if (authUser.uid !in base.effectiveOwnerUserIds() ||
                        ownerUserId !in base.effectiveOwnerUserIds()
                    ) {
                        return@runTransaction null
                    }
                    val updated = base.copy(
                        creatorUserId = healedCreatorUserId(base),
                        name = newName,
                        updatedAtMillis = maxOf(base.updatedAtMillis + 1L, nowMillis)
                    )
                    tx.set(docRef, toFirestoreMap(updated))
                    updated
                }.await()
            }
        }.onFailure { err ->
            Log.i(LOG_TAG, "Group $groupId rename deferred (${err.message})")
        }.getOrNull()
    }

    private suspend fun deleteGroupInFirestoreBestEffort(
        context: Context,
        groupId: String,
        // Fix 315 (6 Dec 2026): member_history docs for these members
        // (the whole member list when the group is deleted, the single
        // leaver when the last member leaves). Deleted BEFORE the group
        // doc — the delete rule needs the group doc to still exist to
        // prove membership/ownership. Best-effort per doc (a failed
        // history delete never blocks the group delete); an orphaned
        // history doc is unreadable once its parent group doc is gone
        // (reads require the group doc). Defaults empty for groups
        // deleted before 142, which persisted no member list — their
        // retry still deletes the group doc only.
        historyUserIds: List<String> = emptyList()
    ): Boolean {
        val db = firestoreOrNull(context) ?: return false
        val authUser = runCatching { Firebase.auth.currentUser }.getOrNull() ?: return false
        if (authUser.uid.isBlank()) return false

        cloudGroupWritesForTest.incrementAndGet()
        // NEW-5: report success so the caller only clears the pending-delete
        // flag when the cloud delete actually landed. (A delete() that
        // completes returns Void/null even on success, so track it with an
        // explicit flag rather than the call's return value.)
        var succeeded = false
        runCatching {
            withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                // Fix 315: group data first, group doc last.
                for (memberUserId in historyUserIds) {
                    runCatching {
                        db.collection("groups").document(groupId)
                            .collection("member_history").document(memberUserId)
                            .delete().await()
                    }.onFailure { err ->
                        Log.i(LOG_TAG, "Group $groupId member_history $memberUserId cloud delete deferred (${err.message})")
                    }
                }
                db.collection("groups").document(groupId).delete().await()
                succeeded = true
            }
        }.onFailure { err ->
            Log.i(LOG_TAG, "Group $groupId cloud delete deferred (${err.message})")
        }
        return succeeded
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

    private suspend fun upsertMemberStatsTransactionBestEffort(
        context: Context,
        groupId: String,
        member: GroupMemberProgress
    ): MemberStatsTxResult {
        // Fix R5-S-P3-5 (Round 5): while groups cloud sync was off, this
        // only failed PERMISSION_DENIED — the flag is ON since 30 Nov 2026,
        // so the guard below is defensive only now.
        if (!GROUPS_CLOUD_SYNC_ENABLED) return MemberStatsTxResult.Failed
        val db = firestoreOrNull(context) ?: return MemberStatsTxResult.Failed
        val authUser = runCatching { Firebase.auth.currentUser }.getOrNull() ?: return MemberStatsTxResult.Failed
        if (authUser.uid.isBlank()) return MemberStatsTxResult.Failed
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
        val hasPendingJoin = groupId in readStringSet(context, KEY_PENDING_JOIN_SYNC_IDS)
        val attemptedMember = java.util.concurrent.atomic.AtomicReference<GroupMemberProgress?>(null)
        val mergedGroup = try {
            // Fix 138 (Round 9 L1-P1-2): 8 s, like every other Firestore
            // op — the old 3.5 s timeout fired first on slow mobile data.
            withTimeout(FIRESTORE_OP_TIMEOUT_MS) {
                db.runTransaction { tx ->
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
                    val newLifetime = ((baseMember?.lifetimeTotalCount ?: 0L) + dLifetime).coerceAtLeast(0L)
                    val dToday = if (member.todayDateKey == (seed?.todayDateKey ?: "")) {
                        delta(member.todayCount, seed?.todayCount ?: 0L)
                    } else {
                        member.todayCount
                    }
                    val newToday = if (baseMember?.todayDateKey == member.todayDateKey) {
                        ((baseMember?.todayCount ?: 0L) + dToday).coerceAtLeast(0L)
                    } else {
                        member.todayCount
                    }
                    val dWeekly = if (member.weeklyDateKey == (seed?.weeklyDateKey ?: "")) {
                        delta(member.weeklyCount, seed?.weeklyCount ?: 0L)
                    } else {
                        member.weeklyCount
                    }
                    val newWeekly = if (baseMember?.weeklyDateKey == member.weeklyDateKey) {
                        ((baseMember?.weeklyCount ?: 0L) + dWeekly).coerceAtLeast(0L)
                    } else {
                        member.weeklyCount
                    }
                    val newMember = member.copy(
                        lifetimeTotalCount = newLifetime,
                        todayCount = newToday,
                        todayDateKey = member.todayDateKey,
                        weeklyCount = newWeekly,
                        weeklyDateKey = member.weeklyDateKey,
                        updatedAtMillis = maxOf(baseMember?.updatedAtMillis ?: 0L, member.updatedAtMillis) + 1L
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
                    val noDelta = baseMember != null &&
                        member.displayName == baseMember.displayName &&
                        newLifetime == baseMember.lifetimeTotalCount &&
                        member.todayDateKey == baseMember.todayDateKey &&
                        newToday == baseMember.todayCount &&
                        member.weeklyDateKey == baseMember.weeklyDateKey &&
                        newWeekly == baseMember.weeklyCount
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
                        members = updatedMembers,
                        serverTotalCount = newServerSum,
                        updatedAtMillis = maxOf(base.updatedAtMillis, newMember.updatedAtMillis)
                    )
                    tx.set(docRef, toFirestoreMap(updated))
                    updated
                }.await()
            }
        } catch (e: TimeoutCancellationException) {
            // Fix 188: the 8 s timeout can fire after the commit landed
            // but before await() returned — treating that as failure
            // would re-send the same delta and double-count (the same
            // hole Fix 185 closed for main counts). Re-read the doc once
            // from the SERVER (a cached read could only show the old
            // values), in NonCancellable so a genuine cancellation
            // cannot interrupt the check either: an exact match on the
            // pushed member means the commit landed.
            val verified = runCatching {
                withContext(NonCancellable) {
                    withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                        db.collection("groups").document(groupId).get(Source.SERVER).await()
                    }?.takeIf { it.exists() }?.let { parseFirestoreGroupDoc(it.id, it.data) }
                }
            }.getOrNull()
            val serverMember = verified?.members?.firstOrNull { it.userId == member.userId }
            val attempted = attemptedMember.get()
            if (verified != null && serverMember != null && attempted != null &&
                serverMember.lifetimeTotalCount == attempted.lifetimeTotalCount &&
                serverMember.todayCount == attempted.todayCount &&
                serverMember.todayDateKey == attempted.todayDateKey &&
                serverMember.weeklyCount == attempted.weeklyCount &&
                serverMember.weeklyDateKey == attempted.weeklyDateKey
            ) {
                lastMemberStatsError = null
                verified
            } else {
                lastMemberStatsError = "Group sync timed out — will retry automatically."
                Log.w(LOG_TAG, "Group $groupId stats push timed out after ${FIRESTORE_OP_TIMEOUT_MS}ms", e)
                null
            }
        } catch (e: FirebaseFirestoreException) {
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
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            lastMemberStatsError = "Group sync failed — will retry automatically."
            Log.w(LOG_TAG, "Group $groupId stats push failed", e)
            null
        }

        if (mergedGroup != null) {
            val mergedMember = mergedGroup.members.firstOrNull { it.userId == member.userId }
            if (mergedMember != null) {
                // Fix 188: reconcile in NonCancellable (Fix 185's
                // pattern) — once the commit has landed, the baseline
                // write and the local merge must complete, or the next
                // push re-sends the same delta and double-counts.
                withContext(NonCancellable) {
                    writeLastSyncedMemberIfNewer(context, groupId, mergedMember)
                    upsertRemoteGroupLocally(context, mergedGroup)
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

    private suspend fun removeMemberInFirestoreTransactionBestEffort(
        context: Context,
        groupId: String,
        userId: String,
        nowMillis: Long
    ): Boolean {
        val db = firestoreOrNull(context) ?: return false
        val authUser = runCatching { Firebase.auth.currentUser }.getOrNull() ?: return false
        if (authUser.uid.isBlank()) return false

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
        runCatching {
            withTimeoutOrNull(FIRESTORE_OP_TIMEOUT_MS) {
                db.runTransaction { tx ->
                    val snap = tx.get(docRef)
                    val base = if (snap.exists()) parseFirestoreGroupDoc(snap.id, snap.data) else return@runTransaction null
                    if (base == null) return@runTransaction null
                    // Adversarial trace fix (15 Dec 2026): the member
                    // is already absent from the cloud base (the
                    // original leave/removal landed, only the flag
                    // survived) — succeed WITHOUT writing. The old
                    // code rewrote the doc anyway, the rules denied
                    // it (nothing to remove), and the pending flag
                    // retried forever.
                    if (base.members.none { it.userId == userId }) {
                        return@runTransaction null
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
                        return@runTransaction null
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
                    val updated = base.copy(
                        members = remaining,
                        ownerUserIds = txOwners,
                        creatorUserId = txCreator,
                        serverTotalCount = remaining.sumOf { it.lifetimeTotalCount.coerceAtLeast(0L) },
                        updatedAtMillis = maxOf(base.updatedAtMillis + 1L, nowMillis)
                    )
                    // Fix 315: the removed member's member_history doc
                    // for this group is deleted in the same transaction
                    // as the members[] drop (atomic together-or-neither).
                    tx.delete(historyRef)
                    tx.set(docRef, toFirestoreMap(updated))
                    updated
                }.await()
                succeeded = true
            }
        }.onFailure { err ->
            Log.i(LOG_TAG, "Group $groupId leave deferred (${err.message})")
        }
        return succeeded
    }

    internal fun mergeRemoteAndLocalGroup(
        local: GroupItem?,
        remote: GroupItem,
        // R4-B1 residual: when this group has a pending join, the local-only
        // members (the joiner) exist locally but not on the server yet. The
        // remote-newer branch used to drop them; keep them until the join
        // syncs. Defaults false so existing callers/tests are unaffected.
        preserveLocalOnlyMembers: Boolean = false,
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
        preserveLocalTargetPeriod: Boolean = false
    ): GroupItem {
        if (local == null) return remote
        val localByUid = local.members.associateBy { it.userId }
        val mergedFromRemote = remote.members.filterNot { it.userId in pendingRemovedUserIds }.map { remoteMember ->
            val localMember = localByUid[remoteMember.userId]
            if (remoteMember.userId == preserveLocalMemberUserId && localMember != null) {
                localMember
            } else if (localMember != null && localMember.updatedAtMillis > remoteMember.updatedAtMillis) {
                localMember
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
                localMember
            } else {
                remoteMember
            }
        }
        val remoteUids = remote.members.mapTo(mutableSetOf()) { it.userId }
        val localOnlyMembers = local.members.filter { it.userId !in remoteUids && it.userId !in pendingRemovedUserIds }
        val mergedMembers = if (remote.updatedAtMillis >= local.updatedAtMillis) {
            if (preserveLocalOnlyMembers) mergedFromRemote + localOnlyMembers else mergedFromRemote
        } else {
            mergedFromRemote + localOnlyMembers
        }
        val summed = mergedMembers.sumOf { it.lifetimeTotalCount.coerceAtLeast(0L) }
        // R3-P2-14: the remote total only matches the members when no merged
        // member was substituted from local. A newer local member (e.g. a
        // reduction) changes the displayed member but the remote sum still
        // included the old value — use the summed members then.
        val mergedDiffersFromRemote = mergedMembers != remote.members
        val resolvedServerTotal = if (remote.updatedAtMillis >= local.updatedAtMillis && !mergedDiffersFromRemote) {
            (remote.serverTotalCount ?: summed).coerceAtLeast(0L)
        } else {
            summed
        }
        val isRemoteNewer = remote.updatedAtMillis >= local.updatedAtMillis
        val resolvedName = if (isRemoteNewer) remote.name else local.name
        val resolvedUpdatedAt = maxOf(remote.updatedAtMillis, local.updatedAtMillis)
        // Multi-owner: keep the newer side's owners; if it has none (old
        // data), keep the other side's instead of dropping them.
        // Fix 143 (Round 9 L2-P1-3): when a pending owner change exists,
        // the LOCAL owners are the intent — the merge must not revert
        // them to the cloud's older list (any other member's stats sync
        // bumps the cloud time past the tap, so the remote-newer branch
        // used to wipe the new owner).
        val resolvedOwners = if (preserveLocalOwners) {
            local.effectiveOwnerUserIds()
                .ifEmpty { remote.effectiveOwnerUserIds() }
        } else {
            (if (isRemoteNewer) remote else local)
                .effectiveOwnerUserIds()
                .ifEmpty { (if (isRemoteNewer) local else remote).effectiveOwnerUserIds() }
        }
        val newerSide = if (isRemoteNewer) remote else local
        // P1-3: the merged creator must be a merged member — a legacy
        // doc whose creator already left heals to the earliest member
        // instead of propagating a creator the rules will reject.
        val resolvedCreator = newerSide.creatorUserId
            .takeIf { creator -> mergedMembers.any { it.userId == creator } }
            ?: mergedMembers.firstOrNull()?.userId
            ?: newerSide.creatorUserId
        val resolvedWeeklyTarget =
            if (preserveLocalWeeklyTarget) local.weeklyTargetCount else newerSide.weeklyTargetCount
        val periodSide = if (preserveLocalTargetPeriod) local else newerSide
        return newerSide.copy(
            name = resolvedName,
            members = mergedMembers,
            creatorUserId = resolvedCreator,
            ownerUserIds = resolvedOwners,
            serverTotalCount = resolvedServerTotal,
            updatedAtMillis = resolvedUpdatedAt,
            weeklyTargetCount = resolvedWeeklyTarget,
            targetPeriodKind = periodSide.targetPeriodKind,
            targetPeriodStartDateKey = periodSide.targetPeriodStartDateKey,
            targetPeriodEndDateKey = periodSide.targetPeriodEndDateKey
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

    // Fix 151 (Round 10 L1-P2-3b): test seam for the
    // toFirestoreMap(parseFirestoreGroupDoc(doc)) round-trip — the stats
    // transaction is allowed only if exactly one member entry changes,
    // so any drift in another member's map is a PERMISSION_DENIED.
    internal fun parseFirestoreGroupDocForTest(docId: String, data: Map<String, Any?>?): GroupItem? =
        parseFirestoreGroupDoc(docId, data)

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
    private fun toFirestoreMap(group: GroupItem, includeTargetPeriodKind: Boolean? = null): Map<String, Any?> {
        val map = mutableMapOf<String, Any?>(
            "id" to group.id,
            "name" to group.name,
            "inviteCode" to GroupLogic.normalizeInviteCode(group.inviteCode),
            "type" to group.type.wireValue,
            "zikrName" to (group.zikrName ?: ""),
            "targetCount" to group.targetCount,
            // Fix 314: 0 = no weekly target (rules validate int 0..100M).
            "weeklyTargetCount" to (group.weeklyTargetCount ?: 0L),
            "creatorUserId" to group.creatorUserId,
            "ownerUserIds" to group.effectiveOwnerUserIds(),
            "memberIds" to group.members.map { it.userId },
            "serverTotalCount" to group.effectiveGroupTotal,
            "createdAtMillis" to group.createdAtMillis,
            "updatedAtMillis" to group.updatedAtMillis,
            "members" to group.members.map { member ->
                // P2-9: joinedAtMillis rides only when known (>0).
                // Legacy members parse as 0 and stay byte-identical,
                // so the rules' exactly-one-member-changes diff for
                // stats/join writes is never broken by the new key
                // appearing on every member at once.
                val memberMap = mutableMapOf<String, Any?>(
                    "userId" to member.userId,
                    "displayName" to member.displayName,
                    "todayCount" to member.todayCount,
                    "todayDateKey" to member.todayDateKey,
                    "lifetimeTotalCount" to member.lifetimeTotalCount,
                    "weeklyCount" to member.weeklyCount,
                    "weeklyDateKey" to member.weeklyDateKey,
                    "updatedAtMillis" to member.updatedAtMillis
                )
                if (member.joinedAtMillis > 0L) {
                    memberMap["joinedAtMillis"] = member.joinedAtMillis
                }
                memberMap
            }
        )
        val writePeriod = includeTargetPeriodKind
            ?: (group.targetPeriodKind != GroupPeriodKind.WEEK ||
                group.targetPeriodStartDateKey.isNotBlank() ||
                group.targetPeriodEndDateKey.isNotBlank())
        if (writePeriod) {
            map["targetPeriodKind"] = group.targetPeriodKind.wireValue
            map["targetPeriodStartDateKey"] = group.targetPeriodStartDateKey
            map["targetPeriodEndDateKey"] = group.targetPeriodEndDateKey
        }
        return map
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseFirestoreGroupDoc(docId: String, data: Map<String, Any?>?): GroupItem? {
        if (data == null) return null
        val name = (data["name"] as? String)?.trim().orEmpty()
        val inviteCode = GroupLogic.normalizeInviteCode((data["inviteCode"] as? String).orEmpty())
        if (name.isEmpty() || inviteCode.isEmpty()) return null
        val type = GroupType.fromWire(data["type"] as? String)
        val zikrName = (data["zikrName"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
        val targetCount = (data["targetCount"] as? Number)?.toLong() ?: DuroodRepository.ONE_CRORE
        // Fix 314: 0 / missing = no weekly target.
        val weeklyTargetCount = (data["weeklyTargetCount"] as? Number)?.toLong()?.takeIf { it > 0L }
        // Fix 324 Item 5: missing = WEEK (old groups predate the field).
        val targetPeriodKind = GroupPeriodKind.fromWire(data["targetPeriodKind"] as? String)
        val targetPeriodStartDateKey = (data["targetPeriodStartDateKey"] as? String)?.trim().orEmpty()
        val targetPeriodEndDateKey = (data["targetPeriodEndDateKey"] as? String)?.trim().orEmpty()
        val creatorUserId = (data["creatorUserId"] as? String).orEmpty()
        val ownerUserIds = (data["ownerUserIds"] as? List<*>)?.mapNotNull { (it as? String)?.trim()?.takeIf { s -> s.isNotEmpty() } } ?: emptyList()
        val serverTotalCount = (data["serverTotalCount"] as? Number)?.toLong()
        val createdAt = (data["createdAtMillis"] as? Number)?.toLong() ?: 0L
        val updatedAt = (data["updatedAtMillis"] as? Number)?.toLong() ?: 0L
        val rawMembers = data["members"] as? List<Map<String, Any?>> ?: emptyList()
        val members = rawMembers.mapNotNull { m ->
            val uid = (m["userId"] as? String)?.trim().orEmpty()
            if (uid.isEmpty()) return@mapNotNull null
            GroupMemberProgress(
                userId = uid,
                displayName = (m["displayName"] as? String)?.trim()?.ifBlank { "Friend" } ?: "Friend",
                todayCount = (m["todayCount"] as? Number)?.toLong() ?: 0L,
                todayDateKey = (m["todayDateKey"] as? String).orEmpty(),
                lifetimeTotalCount = (m["lifetimeTotalCount"] as? Number)?.toLong() ?: 0L,
                weeklyCount = (m["weeklyCount"] as? Number)?.toLong() ?: 0L,
                weeklyDateKey = (m["weeklyDateKey"] as? String) ?: "",
                updatedAtMillis = (m["updatedAtMillis"] as? Number)?.toLong() ?: 0L,
                joinedAtMillis = (m["joinedAtMillis"] as? Number)?.toLong() ?: 0L
            )
        }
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
            targetPeriodEndDateKey = targetPeriodEndDateKey
        )
    }

    private fun encodeGroupJson(group: GroupItem): JSONObject {
        val membersArr = JSONArray()
        group.members.forEach { m ->
            membersArr.put(
                JSONObject().apply {
                    put("userId", m.userId)
                    put("displayName", m.displayName)
                    put("todayCount", m.todayCount)
                    put("todayDateKey", m.todayDateKey)
                    put("lifetimeTotalCount", m.lifetimeTotalCount)
                    put("weeklyCount", m.weeklyCount)
                    put("weeklyDateKey", m.weeklyDateKey)
                    put("updatedAtMillis", m.updatedAtMillis)
                    if (m.joinedAtMillis > 0L) put("joinedAtMillis", m.joinedAtMillis)
                }
            )
        }
        return JSONObject().apply {
            put("id", group.id)
            put("name", group.name)
            put("inviteCode", group.inviteCode)
            put("type", group.type.wireValue)
            if (group.zikrName != null) put("zikrName", group.zikrName)
            put("targetCount", group.targetCount)
            // Fix 314: only written when set — old clients keep working.
            if (group.weeklyTargetCount != null) put("weeklyTargetCount", group.weeklyTargetCount)
            // Fix 324 Item 5: only written when non-default — old
            // clients keep working (missing = WEEK, no custom range).
            if (group.targetPeriodKind != GroupPeriodKind.WEEK) put("targetPeriodKind", group.targetPeriodKind.wireValue)
            if (group.targetPeriodStartDateKey.isNotBlank()) put("targetPeriodStartDateKey", group.targetPeriodStartDateKey)
            if (group.targetPeriodEndDateKey.isNotBlank()) put("targetPeriodEndDateKey", group.targetPeriodEndDateKey)
            put("creatorUserId", group.creatorUserId)
            val ownersArr = JSONArray()
            group.effectiveOwnerUserIds().forEach { ownersArr.put(it) }
            put("ownerUserIds", ownersArr)
            if (group.serverTotalCount != null) put("serverTotalCount", group.serverTotalCount)
            put("createdAtMillis", group.createdAtMillis)
            put("updatedAtMillis", group.updatedAtMillis)
            put("members", membersArr)
        }
    }

    private fun decodeGroupJson(obj: JSONObject): GroupItem? {
        val id = obj.optString("id", "").trim()
        val name = obj.optString("name", "").trim()
        val inviteCode = GroupLogic.normalizeInviteCode(obj.optString("inviteCode", ""))
        if (id.isEmpty() || name.isEmpty() || inviteCode.isEmpty()) return null
        val membersArr = obj.optJSONArray("members") ?: JSONArray()
        val members = buildList {
            for (i in 0 until membersArr.length()) {
                val m = membersArr.optJSONObject(i) ?: continue
                val uid = m.optString("userId", "").trim()
                if (uid.isEmpty()) continue
                add(
                    GroupMemberProgress(
                        userId = uid,
                        displayName = m.optString("displayName", "Friend").ifBlank { "Friend" },
                        todayCount = m.optLong("todayCount", 0L),
                        todayDateKey = m.optString("todayDateKey", ""),
                        lifetimeTotalCount = m.optLong("lifetimeTotalCount", 0L),
                        weeklyCount = m.optLong("weeklyCount", 0L),
                        weeklyDateKey = m.optString("weeklyDateKey", ""),
                        updatedAtMillis = m.optLong("updatedAtMillis", 0L),
                        joinedAtMillis = m.optLong("joinedAtMillis", 0L)
                    )
                )
            }
        }
        val zikrRaw = obj.optString("zikrName", "").trim().takeIf { it.isNotEmpty() }
        val serverTotal = if (obj.has("serverTotalCount")) obj.optLong("serverTotalCount", 0L) else null
        val ownersArr = obj.optJSONArray("ownerUserIds") ?: JSONArray()
        val ownerUserIds = buildList {
            for (i in 0 until ownersArr.length()) {
                val uid = ownersArr.optString(i, "").trim()
                if (uid.isNotEmpty()) add(uid)
            }
        }
        return GroupItem(
            id = id,
            name = name,
            inviteCode = inviteCode,
            type = GroupType.fromWire(obj.optString("type", "")),
            zikrName = zikrRaw,
            targetCount = obj.optLong("targetCount", DuroodRepository.ONE_CRORE),
            creatorUserId = obj.optString("creatorUserId", ""),
            ownerUserIds = ownerUserIds,
            members = members,
            serverTotalCount = serverTotal,
            createdAtMillis = obj.optLong("createdAtMillis", 0L),
            updatedAtMillis = obj.optLong("updatedAtMillis", 0L),
            // Fix 314: 0 / missing = no weekly target.
            weeklyTargetCount = if (obj.has("weeklyTargetCount")) {
                obj.optLong("weeklyTargetCount", 0L).takeIf { it > 0L }
            } else {
                null
            },
            // Fix 324 Item 5: missing = WEEK (old local copies).
            targetPeriodKind = GroupPeriodKind.fromWire(obj.optString("targetPeriodKind", "").takeIf { it.isNotBlank() }),
            targetPeriodStartDateKey = obj.optString("targetPeriodStartDateKey", ""),
            targetPeriodEndDateKey = obj.optString("targetPeriodEndDateKey", "")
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
     * of. Returns how many groups were written. Restored groups carry no
     * pending cloud flags — groups are local-only until groups sync ships.
     */
    fun restoreGroupsFromBackup(context: Context, userId: String, backupGroups: List<GroupItem>): Int {
        if (userId.isBlank() || backupGroups.isEmpty()) return 0
        return synchronized(registryLock) {
        val all = readAllGroups(context)
        val deletedIds = readStringSet(context, KEY_DELETED_GROUP_IDS)
        var restored = 0
        backupGroups.forEach { backup ->
            if (backup.id in deletedIds) return@forEach
            if (backup.members.none { it.userId == userId }) return@forEach
            val local = all[backup.id]
            if (local == null || backup.updatedAtMillis > local.updatedAtMillis) {
                all[backup.id] = backup
                // Fix 188: a restored member is not what this phone last
                // synced — drop its baseline so the next push seeds from
                // the cloud base (clamped ≥ 0) instead of pushing a stale
                // delta that could undo another device's counts.
                clearLastSyncedMember(context, backup.id, userId)
                restored++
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
        return synchronized(registryLock) {
        val all = readAllGroups(context)
        val deletedIds = readStringSet(context, KEY_DELETED_GROUP_IDS)
        val ledger = readGroupDailyLedger(context)
        // Fix 324 Item 1: restore into the restoring user's scope —
        // an old backup (written unscoped) lands under this user only.
        val userLedger = ledger.getOrPut(userId) { linkedMapOf() }
        var restoredDays = 0
        for ((groupId, backupDays) in backupLedger) {
            val local = all[groupId] ?: continue
            if (groupId in deletedIds) continue
            if (local.members.none { it.userId == userId }) continue
            val days = userLedger.getOrPut(groupId) { linkedMapOf() }
            for ((dateKey, backupCount) in backupDays) {
                if (backupCount <= 0L) continue
                val merged = maxOf(days[dateKey] ?: 0L, backupCount)
                if (merged != days[dateKey]) {
                    days[dateKey] = merged
                    restoredDays++
                }
            }
        }
        if (restoredDays > 0) writeGroupDailyLedger(context, ledger)
        restoredDays
        }
    }

    fun resetForTest(context: Context) {
        lastSharedInviteMessageForTest = null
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
