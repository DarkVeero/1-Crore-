package com.example.announcements

import com.example.safeGetIntPreserving

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import com.example.data.DuroodRepository
import com.example.qa.runCatchingCancellable
import com.example.data.local.AppDatabase
import com.example.widget.WidgetAndFloatingBridge
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class ScheduledAnnouncementReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != AnnouncementScheduledDispatcher.ACTION_DISPATCH_SCHEDULED_ANNOUNCEMENT) {
            return
        }
        val announcementId = intent.getStringExtra(AnnouncementScheduledDispatcher.EXTRA_SCHEDULED_ANNOUNCEMENT_ID)
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                AnnouncementScheduledDispatcher.dispatchDueAnnouncements(
                    context = context.applicationContext,
                    specificAnnouncementId = announcementId
                )
            } catch (e: Exception) {
                // Bug-hunt 6 Dec 2026: the receiver coroutine had
                // try/finally but no catch — a throw in the dispatch
                // (Room read in the audience resolution) crashed the
                // whole app process when the alarm fired.
                android.util.Log.w("ScheduledAnnouncementReceiver", "Dispatch failed", e)
                // Round 1 Area C: a failed dispatch must not be the
                // end — arm the bounded retry alarm for this id.
                if (!announcementId.isNullOrBlank()) {
                    runCatching {
                        AnnouncementScheduledDispatcher.scheduleRetryAlarm(
                            context.applicationContext, announcementId
                        )
                    }
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}

object AnnouncementScheduledDispatcher {
    const val ACTION_DISPATCH_SCHEDULED_ANNOUNCEMENT =
        "com.example.announcements.ACTION_DISPATCH_SCHEDULED_ANNOUNCEMENT"
    const val EXTRA_SCHEDULED_ANNOUNCEMENT_ID = "extra_scheduled_announcement_id"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // Fix 135 (Round 9 A3): serialize dispatch runs — see dispatchDueAnnouncements.
    private val dispatchMutex = Mutex()

    // Fix 168 (Round 10 L4-P3-2): the FCM path's check-then-mark
    // (wasPushDispatched → post → markPushDispatched) must be
    // serialized against the dispatcher's runs by the SAME mutex, or a
    // concurrent FCM redelivery can double-post. The FCM handler runs
    // in AnnouncementNotificationHelper, which cannot see the private
    // mutex — this is its (only) way in. The block's result is
    // returned; use value returns inside the block, not bare returns.
    suspend fun <T> withDispatchLock(block: suspend () -> T): T =
        dispatchMutex.withLock { block() }

    private val _dueAnnouncementEvents = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val dueAnnouncementEvents: SharedFlow<String> = _dueAnnouncementEvents.asSharedFlow()

    // Round 7 Area C (P2): scheduled announcements must never
    // dispatch signed out or into a different account. The FCM
    // service already refused pushes with no signed-in user, but
    // the alarm/worker/reschedule paths had no guard at all:
    // sign-out left the store, alarms and retry worker armed, the
    // alarm fired into resolveUserId's fallback user, and an
    // account switch inherited the previous account's copies
    // (posted to the new user, counted against their caps and
    // history). Every entry point now runs ensureStoreOwner first.
    internal sealed interface StoreOwnerCheck {
        /** Proceed; [userId] is the account items must belong to,
         *  or null when identity is not yet known (auth not
         *  initialized — arming/saving only, dispatch re-checks). */
        data class Allowed(val userId: String?) : StoreOwnerCheck
        object Blocked : StoreOwnerCheck
    }

    /**
     * Round 7 Area C (P2): the account guard for every scheduled-
     * announcement entry point.
     * - Explicit signed-out marker: clear alarms/worker/store and
     *   block. (During account deletion the marker is also set —
     *   block, but do NOT clear: a failed delete restores the
     *   session and the schedule must survive it; signOutUser
     *   clears on success.)
     * - Signed-in uid differs from the store owner stamp: account
     *   switch — clear the previous account's copies, stamp the
     *   new account, proceed. Preserved pending work stays
     *   blocked for the new account (pending-owner stamp).
     * - No uid with auth available: dispatch defers (signed out
     *   without the marker, or auth not yet restored at boot —
     *   the reminder precedent: never fire until identity is
     *   proven; app-open reschedule catches up). Arming/saving
     *   still proceeds; the fire-time dispatch decides.
     * [uidOverride] is the test seam (production callers pass
     * nothing): the caller asserts the identity.
     */
    internal fun ensureStoreOwner(
        context: Context,
        forDispatch: Boolean,
        uidOverride: String? = null
    ): StoreOwnerCheck {
        val appContext = context.applicationContext
        val override = uidOverride?.takeIf { it.isNotBlank() }
        if (override == null && WidgetAndFloatingBridge.isSignedOut(appContext)) {
            if (!WidgetAndFloatingBridge.isDeletionInProgress(appContext)) {
                clearScheduledAnnouncementsForSignOut(appContext)
            }
            return StoreOwnerCheck.Blocked
        }
        var authAvailable = true
        val uid = override ?: try {
            Firebase.auth.currentUser?.uid?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            authAvailable = false
            null
        }
        if (uid == null) {
            return if (authAvailable && forDispatch) {
                StoreOwnerCheck.Blocked
            } else {
                StoreOwnerCheck.Allowed(null)
            }
        }
        val owner = AnnouncementScheduleStore.storeOwnerUserId(appContext)
        if (owner != null && owner != uid) {
            clearScheduledAnnouncementsForSignOut(appContext)
        }
        if (AnnouncementScheduleStore.storeOwnerUserId(appContext) != uid) {
            AnnouncementScheduleStore.stampStoreOwner(appContext, uid)
        }
        return StoreOwnerCheck.Allowed(uid)
    }

    /**
     * Round 7 Area C (P2): sign-out / account-switch teardown —
     * every alarm cancelled (kept pending items included: nothing
     * may fire until its owner returns and reschedule re-arms
     * it), the FCM retry worker cancelled, retry attempts wiped,
     * dispatchable store copies removed (pending owner work
     * preserved under its owner stamp), and removed copies'
     * tray notifications cancelled. Idempotent; signOutUser
     * calls it and ensureStoreOwner re-runs it if a path was
     * missed.
     */
    fun clearScheduledAnnouncementsForSignOut(
        context: Context,
        signingOutUserId: String? = null
    ) {
        val appContext = context.applicationContext
        val allIds = AnnouncementScheduleStore.getAllAnnouncements(appContext).map { it.id }
        // Round 8 Area C (P3): the signing-out uid stamps any
        // unstamped pending work the clear preserves.
        AnnouncementScheduleStore
            .clearForSignOutOrAccountSwitch(appContext, signingOutUserId)
        allIds.forEach { cancelAlarmOnly(appContext, it) }
        clearAllRetryAttempts(appContext)
        AnnouncementFcmRetryWorker.cancelAll(appContext, allIds)
        // Round 9 Area C (P2-2): cancel the tray copy of EVERY
        // stored item, kept pending ones included. Only removed
        // (published) ids were cancelled, so a pending item's
        // tray notification survived sign-out and the next
        // account could tap it — showing/destroying the
        // previous account's pending announcement. The tray
        // cannot be partitioned per account; clearing is the
        // partition.
        // P3-14: tag identity + legacy hash id, via the helper.
        allIds.forEach {
            AnnouncementNotificationHelper.cancelTrayNotification(appContext, it)
        }
        // Round 29 Area C (P3): plus every announcement
        // tray item still posted whose id is no longer in
        // the store (cap-evicted / pruned after dispatch)
        // — the per-id cancels above could not name it,
        // so it survived into the next account's tray.
        // Delete reaches here through signOutUser's
        // teardown, like the reminder cancelAll.
        AnnouncementNotificationHelper
            .cancelAllTrayNotifications(appContext)
    }

    // Round 11 Area C (P3-2): fresh tombstone read for one item.
    // Identity unproven at boot falls back to the store-owner
    // stamp for the tombstone key (the armFuture rule); with no
    // uid at all there is no tombstone key to read and the
    // fire-time dispatch decides, as before.
    private fun tombstoneBlocksItem(
        context: Context,
        ownerUid: String?,
        item: AnnouncementItem
    ): Boolean {
        val uid = ownerUid
            ?: AnnouncementScheduleStore.storeOwnerUserId(context)
            ?: return false
        return AnnouncementHistoryStore.isTombstoneBlocking(
            AnnouncementHistoryStore.getTombstonedIds(context, uid),
            item.id, item.updatedAtMillis
        )
    }

    // Round 11 Area C (P3-2): a tombstone-blocked item's stored
    // copy is removed (alarm cancelled) only when the tombstone
    // covers the stored version and the copy is not another
    // account's preserved pending work — the FCM handler's rule.
    private fun removeTombstonedStoredCopy(
        context: Context,
        ownerUid: String?,
        item: AnnouncementItem
    ) {
        val uid = ownerUid
            ?: AnnouncementScheduleStore.storeOwnerUserId(context)
            ?: return
        val tombstoneEntries =
            AnnouncementHistoryStore.getTombstonedIds(context, uid)
        val storedCopy = AnnouncementScheduleStore
            .getAnnouncementById(context, item.id) ?: return
        if (!AnnouncementHistoryStore.shouldRemoveStoredCopyForTombstone(
                tombstoneEntries, item.id, storedCopy.updatedAtMillis
            )
        ) return
        val pendingOwner = storedCopy.takeIf { it.isPendingWork }?.let {
            AnnouncementScheduleStore.pendingOwnerOf(
                it,
                AnnouncementScheduleStore.pendingOwnerUserId(context)
            )
        }
        if (pendingOwner == null || pendingOwner == uid) {
            cancelAlarmOnly(context, item.id)
            AnnouncementScheduleStore.removeAnnouncement(
                context, item.id, item.updatedAtMillis
            )
        }
    }

    /**
     * Returns true only when the stored copy was actually
     * armed (future alarm set) or handed to dispatch (due).
     * Round 9 Area C (P3-6): armFuture counted every item it
     * handed here, including blocked/evicted/other-account
     * ones that armed nothing.
     */
    fun scheduleOrDispatchAnnouncement(
        context: Context,
        item: AnnouncementItem,
        nowMillis: Long = System.currentTimeMillis()
    ): Boolean {
        val appContext = context.applicationContext
        // Round 7 Area C (P2): never save/arm signed out, and a
        // switch clears the previous account's copies first.
        // Round 8 Area C (P3): the guard runs BEFORE the paused
        // branch too — it used to return first, so a paused
        // pending edit was preserved with no owner stamp and the
        // next account adopted it. Signed out, the clear inside
        // ensureStoreOwner already preserved the pending edit
        // (stamped) and cancelled its alarm; during deletion the
        // stored paused copy + blocked dispatch carry it until
        // the delete-failure reschedule.
        val ownerCheck = ensureStoreOwner(appContext, forDispatch = false)
        if (ownerCheck is StoreOwnerCheck.Blocked) return false
        // Fix R5-S-P3-3 (Round 5): a paused announcement gets no alarm —
        // and any alarm set before the pause is cancelled, or it would
        // still fire at its scheduled time.
        if (!item.active) {
            // Round 3 Area C (P1): cancel the ALARM only and
            // preserve a pending offline edit — the old
            // cancelScheduledAnnouncement deleted the stored
            // copy, so pausing offline (the repository saves the
            // pending paused edit, then calls here) destroyed the
            // very edit that still owed the cloud a write.
            // A pending unpause newer than this pause re-arms
            // inside pauseScheduledAnnouncement; that armed
            // result is this call's result.
            return pauseScheduledAnnouncement(appContext, item.id, item.updatedAtMillis)
        }
        // Round 11 Area C (P3-2): tombstone re-check at save.
        // This entry point had none — a stale future snapshot
        // (cloud fetch / redelivery taken before the delete)
        // saved + alarmed a deleted announcement back to life;
        // only armFuture's pre-loop snapshot and the fire-time
        // dispatch checked, and the snapshot itself raced a
        // delete landing mid-loop.
        val scheduleOwnerUid = (ownerCheck as StoreOwnerCheck.Allowed).userId
        if (tombstoneBlocksItem(appContext, scheduleOwnerUid, item)) {
            removeTombstonedStoredCopy(appContext, scheduleOwnerUid, item)
            return false
        }
        // Fix R5-S-P3-1 (Round 5): a push must not overwrite a pending
        // local edit of the same announcement.
        AnnouncementScheduleStore.saveAnnouncement(appContext, item, preservePendingLocalEdit = true)
        // Round 7 Area C (P2): a preserved pending edit belonging
        // to another account is saved (never lost) but not armed
        // or dispatched until its owner returns. Round 8: judge
        // the STORED copy — the incoming published copy is
        // dispatchable for this account even when the preserved
        // pending edit it could not overwrite is not.
        val ownerUid = (ownerCheck as StoreOwnerCheck.Allowed).userId
        // Round 9 Area C (P3-6): judge the copy that actually
        // landed in the store. The cap can evict the just-saved
        // item (store full of pending work) — arming an alarm
        // for an id that is not stored fires into nothing, and
        // counting it as armed was false accounting.
        val storedItem = AnnouncementScheduleStore.getAnnouncementById(appContext, item.id)
            ?: return false
        if (ownerUid != null && !AnnouncementScheduleStore.isItemDispatchableForUser(
                storedItem, ownerUid,
                AnnouncementScheduleStore.storeOwnerUserId(appContext),
                AnnouncementScheduleStore.pendingOwnerUserId(appContext)
            )
        ) {
            return false
        }
        // A preserved pending PAUSE is the stored intent — the
        // incoming active copy must not arm an alarm for it.
        if (!storedItem.active) {
            cancelAlarmOnly(appContext, item.id)
            return false
        }
        if (nowMillis > storedItem.endAtMillis) return false
        // Round 11 Area C (P3-2): re-check at the alarm itself —
        // a delete landing between the save above and here must
        // not leave an armed alarm (or a dispatch launch) for a
        // tombstoned item. Judged on the STORED copy's version.
        if (tombstoneBlocksItem(appContext, scheduleOwnerUid, storedItem)) {
            removeTombstonedStoredCopy(appContext, scheduleOwnerUid, storedItem)
            return false
        }
        // Arm for the stored copy's start (a preserved pending
        // edit may have moved it), not the incoming copy's.
        val triggerAt = storedItem.effectiveStartAtMillis
        if (triggerAt <= nowMillis) {
            scope.launch {
                dispatchDueAnnouncements(
                    context = appContext,
                    nowMillis = nowMillis,
                    specificAnnouncementId = item.id
                )
            }
        } else {
            // R4-D1: exactly ONE trigger — the AlarmManager alarm. It fires whether
            // or not the app is alive (the receiver dispatches), so a second
            // in-process timer only created a double-dispatch race.
            scheduleAlarmManagerTrigger(appContext, item.id, triggerAt)
        }
        return true
    }

    /**
     * Round 8 Area C (P2): arm future announcements learned from
     * the CLOUD fetch. The sign-out/switch clear removes published
     * future copies and cancels their alarms, and the poller has
     * already marked them sent — no FCM re-push is coming. The
     * cloud fetch after re-login DID return them (futureItems,
     * for the Scheduled list) but nothing stored or armed them,
     * so a future announcement silently never fired for anyone
     * who signed out and back in (or switched account) before
     * its start. Active future items now go through
     * scheduleOrDispatchAnnouncement (owner guard + pending-edit
     * preservation + alarm); a paused future item only retracts
     * a stored copy, never mints one. Returns how many active
     * future items were actually armed.
     * Round 9 Area C (P2-3/P3-6): the owner guard runs at
     * entry — the paused branch used to retract/clobber a
     * stored pending unpause with no guard at all (signed
     * out, mid-deletion, or under another account) — and the
     * count only includes items the scheduler really armed
     * (blocked, evicted, other-account and preserved-pause
     * items armed nothing but were counted).
     */
    fun armFutureCloudAnnouncements(
        context: Context,
        futureItems: List<AnnouncementItem>,
        nowMillis: Long = System.currentTimeMillis()
    ): Int {
        val appContext = context.applicationContext
        val ownerCheck = ensureStoreOwner(appContext, forDispatch = false)
        if (ownerCheck is StoreOwnerCheck.Blocked) {
            return 0
        }
        // Round 10 Area C (P2-2): tombstone-aware arming. A cloud
        // fetch that started BEFORE the owner deleted a future
        // announcement can land AFTER the delete — its pre-delete
        // snapshot still lists the item, and arming it here saved +
        // alarmed a deleted announcement back to life. The local
        // delete tombstone (written when the delete lands) now
        // blocks the stale snapshot, version-aware like every
        // other delivery path. Identity unproven at boot falls
        // back to the store-owner stamp for the tombstone key.
        val tombstoneUid = (ownerCheck as StoreOwnerCheck.Allowed).userId
            ?: AnnouncementScheduleStore.storeOwnerUserId(appContext)
        var armed = 0
        for (item in futureItems) {
            if (item.effectiveStartAtMillis <= nowMillis) continue
            // Round 11 Area C (P3-2): re-read the tombstones PER
            // ITEM — the pre-loop snapshot raced a delete landing
            // mid-loop, and the stale snapshot armed the deleted
            // item anyway. scheduleOrDispatchAnnouncement now
            // re-checks at save/alarm too; this fresh read also
            // covers the paused branch below.
            val tombstoneEntries = tombstoneUid?.let {
                AnnouncementHistoryStore.getTombstonedIds(appContext, it)
            }.orEmpty()
            if (AnnouncementHistoryStore.isTombstoneBlocking(
                    tombstoneEntries, item.id, item.updatedAtMillis
                )
            ) {
                continue
            }
            // Round 10 Area C (P2-2, edit twin): a pre-edit snapshot
            // landing after the edit must not overwrite the newer
            // stored copy or re-arm the old start time.
            val storedCopy = AnnouncementScheduleStore
                .getAnnouncementById(appContext, item.id)
            if (storedCopy != null && item.updatedAtMillis > 0L &&
                storedCopy.updatedAtMillis > item.updatedAtMillis
            ) {
                continue
            }
            if (!item.active) {
                if (AnnouncementScheduleStore.getAnnouncementById(appContext, item.id) != null) {
                    pauseScheduledAnnouncement(appContext, item.id, item.updatedAtMillis)
                }
                continue
            }
            if (scheduleOrDispatchAnnouncement(appContext, item, nowMillis)) {
                armed++
            }
        }
        return armed
    }

    fun reschedulePendingAnnouncements(
        context: Context,
        nowMillis: Long = System.currentTimeMillis()
    ) {
        val appContext = context.applicationContext
        // Round 7 Area C (P2): boot/app-open reschedule must not
        // re-arm (or dispatch) signed out or for the previous
        // account — the clear in ensureStoreOwner is the teardown
        // sign-out may have missed.
        val ownerCheck = ensureStoreOwner(appContext, forDispatch = false)
        if (ownerCheck is StoreOwnerCheck.Blocked) return
        val ownerUid = (ownerCheck as StoreOwnerCheck.Allowed).userId
        val storeOwner = AnnouncementScheduleStore.storeOwnerUserId(appContext)
        val pendingOwner = AnnouncementScheduleStore.pendingOwnerUserId(appContext)
        // R3-P2-44: drop announcements whose window already ended, so the
        // store does not keep dead items across restarts.
        AnnouncementScheduleStore.deleteExpiredAnnouncements(appContext, nowMillis)
        val all = AnnouncementScheduleStore.getAllAnnouncements(appContext)
        var hasDue = false
        for (item in all) {
            // Round 7 Area C (P2): another account's preserved
            // pending work is never armed for this account.
            if (ownerUid != null && !AnnouncementScheduleStore.isItemDispatchableForUser(
                    item, ownerUid, storeOwner, pendingOwner
                )
            ) continue
            // Round 12 Area C (P3-5): never re-arm (or dispatch)
            // a tombstoned item — a stored copy that outlived
            // its delete was armed again on every app start /
            // boot. Version-aware, fresh read per item, the
            // armFuture rule.
            if (tombstoneBlocksItem(appContext, ownerUid, item)) {
                // Round 13 Area C (P3-7): skipping left the
                // stored copy AND its already-armed alarm in
                // place — every boot re-skipped it while the
                // alarm still fired into dispatch. Remove the
                // copy + cancel the alarm (pending-owner and
                // newer-version guards inside).
                removeTombstonedStoredCopy(appContext, ownerUid, item)
                continue
            }
            // Fix 113 (Round 6 P2-1): never re-arm an alarm for a paused
            // announcement — a reload must not resurrect its push.
            if (!item.active) continue
            // Fix 119 (Round 7 A-P2-1): version-aware — a re-push of a
            // newer version must flow; only the same version is blocked.
            if (AnnouncementScheduleStore.wasPushDispatched(appContext, item.id, item.updatedAtMillis)) continue
            if (nowMillis > item.endAtMillis) continue
            val triggerAt = item.effectiveStartAtMillis
            if (triggerAt <= nowMillis) {
                hasDue = true
            } else {
                // R4-D1: exactly ONE trigger — the AlarmManager alarm (see above).
                scheduleAlarmManagerTrigger(appContext, item.id, triggerAt)
            }
        }
        // R3-P2-43: ONE dispatch run for all due items, not one coroutine
        // per item. The per-item launches each re-read the whole DB and
        // raced on the dispatched flag, so two runs could both post and
        // double-count against the daily cap. A single call iterates the due
        // candidates in order, with one audience resolution and sequential
        // cap accounting.
        if (hasDue) {
            scope.launch {
                dispatchDueAnnouncements(context = appContext, nowMillis = nowMillis)
            }
        }
    }

    // Fix R5-U-P3-2 (Round 5): the request code used to mask the id hash
    // to 28 bits, so two announcements could collide and one alarm
    // silently overwrote the other's. The full 32-bit hash is used now.
    private fun announcementRequestCode(announcementId: String): Int =
        announcementId.hashCode() + 7000

    // The pre-fix 28-bit code — cancel still tries it, so alarms armed by
    // an older build are cancelled after the update.
    private fun legacyAnnouncementRequestCode(announcementId: String): Int =
        ((announcementId.hashCode() and 0x0FFFFFFF) + 7000)

    /**
     * Round 1 P2-3: cancel a scheduled announcement completely — remove it from
     * the schedule store AND cancel its AlarmManager alarm. Deleting only the
     * cloud doc left the local schedule + alarm in place, so the announcement
     * could still pop up / push on the owner's own phone until its window
     * expired. The alarm PendingIntent must match the scheduled one exactly
     * (same receiver, action, request code and flags) or cancel() is a no-op.
     */
    fun cancelScheduledAnnouncement(context: Context, announcementId: String) {
        if (announcementId.isBlank()) return
        val appContext = context.applicationContext
        AnnouncementScheduleStore.removeAnnouncement(appContext, announcementId)
        cancelAlarmOnly(appContext, announcementId)
    }

    /**
     * Round 6 Area C (P1): full local purge for an announcement
     * whose cloud delete has LANDED (the pending-delete replay) —
     * schedule store + alarm (cancelScheduledAnnouncement), the
     * history entry (+ permanent tombstone), and the tray copy
     * (same id formula as the post path: hashCode + 4000). The
     * replay used to drop only its queue entry, leaving the local
     * copy scheduled and tappable after the cloud doc was deleted.
     */
    fun purgeDeletedAnnouncementLocally(
        context: Context,
        userId: String,
        announcementId: String
    ) {
        if (announcementId.isBlank()) return
        val appContext = context.applicationContext
        cancelScheduledAnnouncement(appContext, announcementId)
        AnnouncementHistoryStore.removeAnnouncementById(
            context = appContext,
            userId = userId,
            announcementId = announcementId
        )
        // P3-14: tag identity + legacy hash id, via the helper.
        AnnouncementNotificationHelper.cancelTrayNotification(
            appContext, announcementId
        )
    }

    // Round 3 Area C (P1): the pause twin of
    // cancelScheduledAnnouncement — alarm cancelled, tray copy
    // is the caller's job, and a pending offline edit survives
    // (marked paused) instead of being deleted with the stored
    // copy. FCM retract + cloud-sync pause route here too.
    /** Returns true only when a newer pending unpause was
     *  re-armed instead of paused (Round 9 Area C P3-6
     *  accounting); a landed pause returns false. */
    fun pauseScheduledAnnouncement(
        context: Context,
        announcementId: String,
        versionMillis: Long = 0L,
        syncCommit: Boolean = false
    ): Boolean {
        if (announcementId.isBlank()) return false
        val appContext = context.applicationContext
        // Round 6 Area C (P2): a pending unpause newer than this
        // pause wins (see removeAnnouncementPreservingPending) —
        // cancelling its alarm here would strand it until the next
        // app open even though the copy itself was preserved.
        // Re-arm/dispatch it instead of pausing.
        // Round 9 Area C (P2-3): the compare now also covers
        // the production version-0 pending copy.
        val stored = AnnouncementScheduleStore.getAnnouncementById(appContext, announcementId)
        if (AnnouncementScheduleStore.isPendingIntentNewerThanPause(stored, versionMillis)) {
            return scheduleOrDispatchAnnouncement(appContext, stored!!)
        }
        AnnouncementScheduleStore.removeAnnouncementPreservingPending(
            appContext, announcementId, versionMillis, syncCommit
        )
        cancelAlarmOnly(appContext, announcementId)
        return false
    }

    // AlarmManager cancel only — the stored copy is untouched.
    fun cancelAlarmOnly(context: Context, announcementId: String) {
        if (announcementId.isBlank()) return
        val appContext = context.applicationContext
        val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        // Round 16 Area C (P3-14): the alarm intent's data URI
        // carries the full id, so a request-code hash
        // collision cannot merge two announcements' alarms.
        // Cancel tries the new data intent AND the legacy
        // no-data intent, at both request codes, so an alarm
        // armed by any older build is still cancelled.
        val intents = listOf(true, false).map { withData ->
            Intent(appContext, ScheduledAnnouncementReceiver::class.java).apply {
                action = ACTION_DISPATCH_SCHEDULED_ANNOUNCEMENT
                if (withData) {
                    data = android.net.Uri.parse(
                        announcementPendingIntentData("alarm", announcementId)
                    )
                }
                putExtra(EXTRA_SCHEDULED_ANNOUNCEMENT_ID, announcementId)
            }
        }
        // Fix R5-U-P3-2: cancel both the current code and the legacy
        // 28-bit code, so an alarm armed by an older build is still
        // cancelled after the update.
        for (intent in intents) {
            for (requestCode in listOf(
                announcementRequestCode(announcementId),
                legacyAnnouncementRequestCode(announcementId)
            )) {
                val pendingIntent = PendingIntent.getBroadcast(
                    appContext,
                    requestCode,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                runCatching { alarmManager.cancel(pendingIntent) }
                runCatching { pendingIntent.cancel() }
            }
        }
    }

    // Round 1 Area C: bounded retry alarm. An item that was due but
    // could not post (10-min gap, daily cap, notifications off, a
    // dispatch exception) used to wait for the next app open — the
    // one alarm had already fired. Retries at +11 min, +1 h, +6 h
    // per id+version, then stops (app-open reschedule remains).
    private const val RETRY_PREFS_NAME = "one_crore_announcement_dispatch_retry"
    // Round 4 Area C (P3): insertion order of the retry keys, so
    // cap eviction drops the OLDEST key. prefs.all.keys is
    // unordered — the old take() could evict a live retry (attempt
    // 1 of 3, armed minutes ago) and keep spent keys forever.
    private const val KEY_RETRY_ORDER = "__retry_order"
    internal const val MAX_RETRY_KEYS = 100

    // Round 14 Area C (P3-4): structured retry identity. The
    // legacy key "retry_<id>_<version>" plus a PREFIX clear
    // (startsWith("retry_<id>_")) meant clearing id "a" also
    // wiped the retry attempts of id "a_1" (and any id that
    // merely starts with another). New keys escape the id
    // (\\ and \_) under a "retry2_" prefix, and clearing
    // parses each key and compares the id EXACTLY — legacy
    // keys parse by their last underscore, so they clear
    // exactly too, and a legacy attempt count migrates to
    // the new key instead of resetting the bounded retries.
    internal fun encodeRetryKey(announcementId: String, versionMillis: Long): String {
        val escaped = announcementId
            .replace("\\", "\\\\").replace("_", "\\_")
        val version = if (versionMillis in
            0L..AnnouncementParser.MAX_TIMESTAMP_MILLIS
        ) versionMillis else 0L
        return "retry2_${escaped}_$version"
    }

    internal fun legacyRetryKey(announcementId: String, versionMillis: Long): String =
        "retry_${announcementId}_$versionMillis"

    /** (id, version) for a retry key, new or legacy; null
     * for any other prefs key (incl. the order list). */
    internal fun parseRetryKey(key: String): Pair<String, Long>? {
        if (key.startsWith("retry2_")) {
            val body = key.removePrefix("retry2_")
            var idx = -1
            var i = 0
            while (i < body.length) {
                when {
                    body[i] == '\\' && i + 1 < body.length &&
                        (body[i + 1] == '\\' || body[i + 1] == '_') -> i += 2
                    body[i] == '_' -> { idx = i; i++ }
                    else -> i++
                }
            }
            if (idx <= 0 || idx == body.lastIndex) return null
            val version = body.substring(idx + 1).toLongOrNull() ?: return null
            if (version < 0L ||
                version > AnnouncementParser.MAX_TIMESTAMP_MILLIS
            ) return null
            val rawId = body.substring(0, idx)
            val out = StringBuilder(rawId.length)
            var j = 0
            while (j < rawId.length) {
                if (rawId[j] == '\\' && j + 1 < rawId.length &&
                    (rawId[j + 1] == '\\' || rawId[j + 1] == '_')
                ) {
                    out.append(rawId[j + 1])
                    j += 2
                } else {
                    out.append(rawId[j])
                    j++
                }
            }
            return out.toString() to version
        }
        if (key.startsWith("retry_")) {
            val body = key.removePrefix("retry_")
            val idx = body.lastIndexOf('_')
            if (idx <= 0 || idx == body.lastIndex) return null
            val version = body.substring(idx + 1).toLongOrNull() ?: return null
            if (version < 0L ||
                version > AnnouncementParser.MAX_TIMESTAMP_MILLIS
            ) return null
            return body.substring(0, idx) to version
        }
        return null
    }

    internal fun retryKeyBelongsTo(key: String, announcementId: String): Boolean =
        parseRetryKey(key)?.first == announcementId
    private val RETRY_DELAYS_MILLIS = longArrayOf(
        11L * 60L * 1000L, 60L * 60L * 1000L, 6L * 60L * 60L * 1000L
    )

    fun scheduleRetryAlarm(
        context: Context,
        announcementId: String,
        versionMillis: Long = 0L,
        nowMillis: Long = System.currentTimeMillis()
    ) {
        AnnouncementStoreLock.withLock {
        if (!OrderedIdListStore
                .isStorableAnnouncementId(announcementId)
        ) return
        val appContext = context.applicationContext
        // Round 7 Area C (P2): no retry alarm signed out — the
        // receiver's failure path and the dispatch loop both land
        // here, and a surviving retry would fire into the
        // signed-out guard (or the next account) for nothing.
        if (WidgetAndFloatingBridge.isSignedOut(appContext)) return
        val prefs = appContext.getSharedPreferences(RETRY_PREFS_NAME, Context.MODE_PRIVATE)
        val key = encodeRetryKey(announcementId, versionMillis)
        val legacyKey = legacyRetryKey(announcementId, versionMillis)
        // Migrate a legacy attempt count — the bounded retry
        // budget must not reset just because the key shape did.
        // Round 32 Area C (P3-5): each retry count reads
        // guarded on its own — a corrupt-typed value is
        // 0 for that key, the legacy twin still counts.
        // Round 37 Area C (F11c): a corrupt-typed count
        // is preserved aside before the write below
        // overwrites it (safeGetIntPreserving recovers
        // a numeric string/Long losslessly), and the
        // attempt clamps into [0, size] — both keys
        // negative read as attempt -5, passed the spent
        // check, and crashed on RETRY_DELAYS_MILLIS[-5].
        // Round 42 Area C (F13): leading-zero /
        // legacy variants of the same id+version
        // share ONE budget — max attempt wins and
        // every variant key is removed below.
        val canonicalVersion = parseRetryKey(key)?.second ?: 0L
        // Round 43 Area C: exact matches first,
        // wherever they sit in map order — a
        // take(1_000) head missed the variant and
        // its attempt budget reset.
        val variantKeys = prefs.all.keys.asSequence()
            .filter { candidate ->
                val parsed = parseRetryKey(candidate)
                parsed != null &&
                    parsed.first == announcementId &&
                    parsed.second == canonicalVersion
            }.take(1_000).toList()
        val attempt = (variantKeys + key + legacyKey)
            .distinct()
            .maxOfOrNull {
                prefs.safeGetIntPreserving(it, 0)
            }?.coerceIn(0, RETRY_DELAYS_MILLIS.size) ?: 0
        if (attempt >= RETRY_DELAYS_MILLIS.size) return
        val editor = prefs.edit().putInt(key, attempt + 1)
        variantKeys.filter { it != key }
            .forEach { editor.remove(it) }
        if (legacyKey != key) editor.remove(legacyKey)
        // Round 3 Area C: retry keys are bounded — one key per
        // id+version accumulated forever (only a successful post
        // cleared its own). Past the cap, other ids' spent keys
        // drop; the current key always lands.
        // Round 4 Area C (P3): evict oldest-first by the recorded
        // order (re-arming a key moves it to the newest end);
        // legacy keys with no order entry sort oldest.
        val liveKeys = prefs.all.keys.asSequence()
            .filter { parseRetryKey(it) != null }
            .toSet()
        val order = OrderedIdListStore.read(prefs, KEY_RETRY_ORDER, MAX_RETRY_KEYS)
            .filter { it in liveKeys && it != key && it != legacyKey }
            .toMutableList()
        val unordered = liveKeys.filter {
            it != key && it != legacyKey && it !in order
        }
        val evictionQueue = (unordered + order).toMutableList()
        val evictCount = (evictionQueue.size -
            MAX_RETRY_KEYS + 1).coerceAtLeast(0)
        if (evictCount > 0) {
            evictionQueue.take(evictCount)
                .forEach { editor.remove(it) }
            evictionQueue.subList(0, evictCount).clear()
        }
        OrderedIdListStore.write(
            editor, KEY_RETRY_ORDER,
            evictionQueue + key, MAX_RETRY_KEYS
        )
        editor.apply()
        scheduleAlarmManagerTrigger(
            appContext, announcementId, nowMillis.coerceIn(
                0L, AnnouncementParser.MAX_TIMESTAMP_MILLIS
            ) + RETRY_DELAYS_MILLIS[attempt]
        )
        }
    }

    internal fun clearRetryAttempts(context: Context, announcementId: String) {
        AnnouncementStoreLock.withLock {
        val prefs = context.applicationContext
            .getSharedPreferences(RETRY_PREFS_NAME, Context.MODE_PRIVATE)
        val editor = prefs.edit()
        // Exact-id parse, never a prefix: clearing "a" must
        // not wipe "a_1"'s attempts (P3-4).
        val removed = prefs.all.keys.asSequence()
            .filter { retryKeyBelongsTo(it, announcementId) }
            .take(1_000)
            .toList()
        removed.forEach { editor.remove(it) }
        OrderedIdListStore.write(
            editor, KEY_RETRY_ORDER,
            OrderedIdListStore.read(
                prefs, KEY_RETRY_ORDER, MAX_RETRY_KEYS
            ).filter { it !in removed },
            MAX_RETRY_KEYS
        )
        editor.apply()
        }
    }

    // Round 7 Area C (P2): wipe every retry attempt (sign-out /
    // account-switch teardown) — a kept attempt count would eat
    // the next account's bounded retries for the same id.
    private fun clearAllRetryAttempts(context: Context) {
        AnnouncementStoreLock.withLock {
            context.applicationContext
                .getSharedPreferences(RETRY_PREFS_NAME, Context.MODE_PRIVATE)
                .edit().clear().commit()
        }
    }

    private fun scheduleAlarmManagerTrigger(
        context: Context,
        announcementId: String,
        triggerAtMillis: Long
    ) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val intent = Intent(context, ScheduledAnnouncementReceiver::class.java).apply {
            action = ACTION_DISPATCH_SCHEDULED_ANNOUNCEMENT
            // P3-14: full-id data URI in PendingIntent identity.
            data = android.net.Uri.parse(
                announcementPendingIntentData("alarm", announcementId)
            )
            putExtra(EXTRA_SCHEDULED_ANNOUNCEMENT_ID, announcementId)
        }
        val requestCode = announcementRequestCode(announcementId)
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !alarmManager.canScheduleExactAlarms()) {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerAtMillis,
                    pendingIntent
                )
            } else {
                // minSdk 23: setExactAndAllowWhileIdle exists on every
                // device the app can install on; no pre-M path (the old
                // API 21-22 setExact branch was dead code — R4-A-P3-7).
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerAtMillis,
                    pendingIntent
                )
            }
        } catch (_: SecurityException) {
            runCatching {
                alarmManager.set(AlarmManager.RTC_WAKEUP, triggerAtMillis, pendingIntent)
            }
        }
    }

    suspend fun resolveAudienceContextFromDatabase(
        context: Context,
        db: AppDatabase = AppDatabase.getInstance(context),
        userIdOverride: String? = null,
        nowMillis: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault()
    ): Pair<String, AnnouncementAudienceContext> {
        val appContext = context.applicationContext
        val userId = WidgetAndFloatingBridge.resolveUserId(appContext, db, userIdOverride)
        val todayKey = Instant.ofEpochMilli(
            nowMillis.coerceIn(
                AnnouncementParser.MIN_TIMESTAMP_MILLIS,
                AnnouncementParser.MAX_TIMESTAMP_MILLIS
            )
        ).atZone(zoneId).toLocalDate().toString()
        // Round 13 Area C (P3-4): runCatchingCancellable — plain
        // runCatching swallowed CancellationException from the
        // suspend DAO reads, so a cancelled dispatch kept
        // resolving (and caching) an audience in a dead scope.
        val profile = runCatchingCancellable { db.userProfileDao().getProfile(userId) }.getOrNull()
        val todayCount = runCatchingCancellable { db.dailyCountDao().getDay(userId, todayKey)?.count ?: 0L }.getOrDefault(0L)
        // Round 41 Area A F4: audience target
        // clamped like every display/judgement.
        val dailyTarget = com.example.boundedDisplayDailyTarget(
            profile?.dailyTarget
                ?: DuroodRepository.DEFAULT_DAILY_TARGET
        )

        // S-P3-2: the old code loaded EVERY daily row (getAllDays) just to
        // find today + the latest active day. Three aggregates give the exact
        // same answers: max(updatedAt) over past active days and the latest
        // past dateKey. dateStart is monotonic in dateKey, so the max
        // dateStart is the latest key's start — maxOf over the set equals
        // max(max(updatedAt), dateStart(latest key)).
        // Round 16 Area C (P3-7 twin): malformed dateKeys from
        // the string-compare DAO aggregates never count as
        // activity (same rule as the MainViewModel resolver).
        val latestActiveDateKey = runCatchingCancellable { db.dailyCountDao().getLatestActiveDateKey(userId, todayKey) }.getOrNull()
            ?.takeIf { isValidAudienceDateKey(it, todayKey) }
        val latestPastDateKey = runCatchingCancellable { db.dailyCountDao().getLatestPastActiveDateKey(userId, todayKey) }.getOrNull()
            ?.takeIf { isValidAudienceDateKey(it, todayKey) && it < todayKey }
        val maxPastUpdatedAtMillis = runCatchingCancellable { db.dailyCountDao().getMaxPastActiveUpdatedAtMillis(userId, todayKey) }.getOrNull() ?: 0L
        // Fix R2-S-P3-1 (Round 2): cap the updatedAt contribution at the
        // latest counted day's end. A History edit of an old day stamps
        // updatedAtMillis = now on that row, and without the cap the edit
        // makes the user look active today even with zero counts for days.
        // A legit same-day count is always inside its own day, so the cap
        // never moves a real count.
        val latestPastDayEndMillis = latestPastDateKey?.let { key ->
            runCatching { LocalDate.parse(key).plusDays(1).atStartOfDay(zoneId).toInstant().toEpochMilli() - 1L }.getOrDefault(0L)
        } ?: 0L
        val latestPastDayMillis = maxOf(
            minOf(maxPastUpdatedAtMillis, latestPastDayEndMillis),
            latestPastDateKey?.let { key ->
                runCatching { LocalDate.parse(key).atStartOfDay(zoneId).toInstant().toEpochMilli() }.getOrDefault(0L)
            } ?: 0L
        )

        val cachedAudience = AnnouncementFrequencyStore.readCachedAudienceContext(appContext, userId)

        // Fix 70: last-active comes ONLY from counted days. App opens do not
        // refresh it (owner definition: 3+ days without counting = inactive).
        val resolvedLastActiveMillis = when {
            todayCount > 0L -> nowMillis
            latestPastDayMillis > 0L -> latestPastDayMillis
            // Round 15 Area C (P3-6): a cached stamp from the
            // future is not evidence of activity (see the
            // past-only DAO queries + MainViewModel resolver).
            cachedAudience != null &&
                cachedAudience.lastActiveAtMillis in 1L..nowMillis ->
                cachedAudience.lastActiveAtMillis
            else -> 0L
        }

        val resolvedContext = AnnouncementAudienceContext(
            todayCount = todayCount,
            dailyTarget = dailyTarget,
            lastActiveAtMillis = resolvedLastActiveMillis,
            latestActiveDateKey = latestActiveDateKey
                ?: cachedAudience?.latestActiveDateKey
                    ?.takeIf { isValidAudienceDateKey(it, todayKey) }
        )
        AnnouncementFrequencyStore.cacheAudienceContext(appContext, userId, resolvedContext)
        return userId to resolvedContext
    }

    suspend fun dispatchDueAnnouncements(
        context: Context,
        nowMillis: Long = System.currentTimeMillis(),
        specificAnnouncementId: String? = null,
        db: AppDatabase = AppDatabase.getInstance(context),
        userIdOverride: String? = null
    ): Int = dispatchMutex.withLock {
        // Fix 135 (Round 9 A3): the check-then-post sequence below
        // (wasPushDispatched filter → post → markPushDispatched) is not
        // atomic, and this function is launched from three independent
        // entry points (scheduleOrDispatchAnnouncement, reschedulePending-
        // Announcements, ScheduledAnnouncementReceiver), so two overlapping
        // runs could both post the same item and burn two daily-cap slots.
        // One mutex serializes all runs. (The body keeps its original
        // indentation inside this block.)
        val appContext = context.applicationContext
        // Round 7 Area C (P2): the dispatch guard — signed out (or
        // identity unproven) posts nothing and clears the armed
        // state; an account switch clears the previous account's
        // copies before anything can post to the new user. Before
        // this, a signed-out alarm resolved the fallback user and
        // posted anyway.
        val ownerCheck = ensureStoreOwner(
            appContext, forDispatch = true, uidOverride = userIdOverride
        )
        if (ownerCheck is StoreOwnerCheck.Blocked) return@withLock 0
        val ownerUid = (ownerCheck as StoreOwnerCheck.Allowed).userId
        val storeOwner = AnnouncementScheduleStore.storeOwnerUserId(appContext)
        val pendingOwner = AnnouncementScheduleStore.pendingOwnerUserId(appContext)
        val all = AnnouncementScheduleStore.getAllAnnouncements(appContext)
        val dueCandidates = all.filter { item ->
            (specificAnnouncementId == null || item.id == specificAnnouncementId) &&
                // Round 7 Area C (P2): another account's preserved
                // pending work never dispatches for this account.
                (ownerUid == null || AnnouncementScheduleStore.isItemDispatchableForUser(
                    item, ownerUid, storeOwner, pendingOwner
                )) &&
                // Fix 119 (Round 7 A-P2-1): version-aware — a re-push of a
                // newer version must flow; only the same version is blocked.
                !AnnouncementScheduleStore.wasPushDispatched(appContext, item.id, item.updatedAtMillis) &&
                nowMillis in item.effectiveStartAtMillis..item.endAtMillis
        }
        if (dueCandidates.isEmpty()) return@withLock 0

        val (userId, _) = resolveAudienceContextFromDatabase(
            context = appContext,
            db = db,
            userIdOverride = userIdOverride,
            nowMillis = nowMillis
        )

        // Round 4 Area C (P3): a tombstoned (deleted) announcement
        // never dispatches, however its copy got back into the
        // store (redelivered pre-delete push, stale retry worker).
        val tombstonedIds = AnnouncementHistoryStore.getTombstonedIds(appContext, userId)

        var dispatchedCount = 0
        // Round 5 Area C (P2): version-aware — a copy newer than an
        // expiry tombstone (owner extension) dispatches normally.
        for (snapshot in dueCandidates.filter {
            !AnnouncementHistoryStore.isTombstoneBlocking(
                tombstonedIds, it.id, it.updatedAtMillis
            )
        }.sortedWith(
            compareByDescending<AnnouncementItem> { it.isUrgent }
                .thenByDescending { it.priority }
                .thenByDescending { it.effectiveStartAtMillis }
                .thenBy { it.id }
        )) {
            // Round 7 Area C (P2): sign-out / account switch
            // mid-loop stops the remaining posts — the teardown
            // clear runs concurrently and the rest of this run
            // belongs to an account that is no longer signed in.
            if (userIdOverride.isNullOrBlank() &&
                (WidgetAndFloatingBridge.isSignedOut(appContext) ||
                    (ownerUid != null &&
                        runCatching { Firebase.auth.currentUser?.uid }.getOrNull()
                            ?.takeIf { it.isNotBlank() }
                            ?.let { it != ownerUid } == true))
            ) {
                return@withLock dispatchedCount
            }
            // Round 18 Area C (P3-5): fresh now + audience per
            // item. The loop judged every item against the
            // entry-time nowMillis and one audience snapshot,
            // but each post can spend up to the 15s banner
            // deadline — by item three, expiry / show-once /
            // audience (the user just counted, completing the
            // daily target) were all stale. A caller-supplied
            // future nowMillis (tests) still wins via maxOf.
            val itemNowMillis = maxOf(
                nowMillis, System.currentTimeMillis()
            )
            val (_, audienceContext) =
                resolveAudienceContextFromDatabase(
                    context = appContext,
                    db = db,
                    userIdOverride = userId,
                    nowMillis = itemNowMillis
                )
            // Round 17 Area C (P3): re-read the stored copy per
            // item — dueCandidates is a snapshot from before the
            // loop, so a pause/delete/edit landing mid-loop
            // (FCM retract, owner edit, cloud sync) still posted
            // the stale form. A copy that is gone, no longer
            // dispatchable for this account, already dispatched
            // at its current version, or outside its (possibly
            // edited) window is skipped; the fresh copy is what
            // eligibility and the post below judge.
            val item = AnnouncementScheduleStore
                .getAnnouncementById(appContext, snapshot.id)
                ?.takeIf { current ->
                    (ownerUid == null ||
                        AnnouncementScheduleStore.isItemDispatchableForUser(
                            current, ownerUid,
                            AnnouncementScheduleStore
                                .storeOwnerUserId(appContext),
                            AnnouncementScheduleStore
                                .pendingOwnerUserId(appContext)
                        )) &&
                        !AnnouncementScheduleStore.wasPushDispatched(
                            appContext, current.id, current.updatedAtMillis
                        ) &&
                        itemNowMillis in current.effectiveStartAtMillis..current.endAtMillis
                } ?: continue
            // Round 10 Area C (P2-2): re-read the tombstones per
            // item — the set above is a snapshot from before the
            // loop, so a delete landing mid-loop (or after a stale
            // refresh re-armed the copy) still posted from the
            // local store with no fresh check.
            if (AnnouncementHistoryStore.isTombstoneBlocking(
                    AnnouncementHistoryStore.getTombstonedIds(appContext, userId),
                    item.id, item.updatedAtMillis
                )
            ) {
                continue
            }
            if (!AnnouncementFrequencyStore.isEligibleForPush(
                    context = appContext,
                    userId = userId,
                    announcement = item,
                    nowMillis = itemNowMillis,
                    audienceContext = audienceContext
                )
            ) {
                // R3-P2-38: do NOT mark dispatched on eligibility failure —
                // the reason is often transient (daily cap, 10-min gap), and
                // marking here lost the push forever. The item stays due and
                // is re-evaluated on the next cycle.
                // Round 1 Area C: that next cycle needs a trigger even
                // with the app closed — bounded retry alarm. (An
                // audience-blocked item simply exhausts its retries.)
                if (item.active && item.targetAudience != AnnouncementAudience.UNKNOWN) {
                    scheduleRetryAlarm(appContext, item.id, item.updatedAtMillis, itemNowMillis)
                }
                continue
            }

            val posted = AnnouncementNotificationHelper.showAnnouncementPushNotification(
                context = appContext,
                title = item.title,
                body = item.body,
                announcementId = item.id,
                url = item.buttonUrl,
                isUrgent = item.isUrgent,
                imageUrl = item.imageUrl,
                // Fix 298: show-once state for the stale-tap refusal.
                showOnce = item.showOnce,
                startAtMillis = item.effectiveStartAtMillis,
                updatedAtMillis = item.updatedAtMillis,
                // Round 11 Area C (P3-1): tray re-check uid.
                expectedUserId = userId,
                // Round 18 Area C (P3-5): re-judge at the
                // post itself, after the banner download —
                // fresh clock, stored copy still current and
                // undispatched, no tombstone, and eligibility
                // (expiry / show-once / audience / caps) at
                // that moment.
                prePostGate = {
                    val postNowMillis = maxOf(
                        itemNowMillis, System.currentTimeMillis()
                    )
                    val current = AnnouncementScheduleStore
                        .getAnnouncementById(appContext, item.id)
                    // Round 19 Area C (P3-1): re-resolve the
                    // audience HERE, after the banner
                    // download. The gate used the pre-download
                    // snapshot, so a user who completed the
                    // daily target (or went inactive/active)
                    // during the download was judged on stale
                    // counts. A resolved user other than this
                    // dispatch's user fails the gate outright.
                    val (postUserId, postAudienceContext) =
                        resolveAudienceContextFromDatabase(
                            context = appContext,
                            db = db,
                            userIdOverride = userId,
                            nowMillis = postNowMillis
                        )
                    current != null &&
                        current == item &&
                        postUserId == userId &&
                        postNowMillis in
                            current.effectiveStartAtMillis..
                            current.endAtMillis &&
                        !AnnouncementScheduleStore.wasPushDispatched(
                            appContext, current.id,
                            current.updatedAtMillis
                        ) &&
                        !AnnouncementHistoryStore
                            .isTombstoneBlocking(
                                AnnouncementHistoryStore
                                    .getTombstonedIds(
                                        appContext, userId
                                    ),
                                current.id,
                                current.updatedAtMillis
                            ) &&
                        AnnouncementFrequencyStore.isEligibleForPush(
                            context = appContext,
                            userId = userId,
                            announcement = current,
                            nowMillis = postNowMillis,
                            audienceContext = postAudienceContext
                        )
                }
            )
            if (!posted) {
                // Round 1 Area C: post failed (e.g. notifications
                // off) — not marked dispatched, retry alarm armed.
                scheduleRetryAlarm(appContext, item.id, item.updatedAtMillis, itemNowMillis)
            }
            if (posted) {
                clearRetryAttempts(appContext, item.id)
                // R3-P2-38: mark dispatched only once the push was actually
                // posted — a failed post (e.g. permission denied) must not
                // consume the announcement. Fix 119 (Round 7 A-P2-1): stamp
                // the version, so a later re-push of a newer version flows.
                AnnouncementScheduleStore.markPushDispatched(appContext, item.id, item.updatedAtMillis)
                // Fix 73: record the push as a show of THIS announcement too,
                // so maxShowsPerDay counts pushes (not just popups).
                AnnouncementFrequencyStore.recordPushShown(appContext, userId, item, itemNowMillis)
                AnnouncementHistoryStore.recordAnnouncement(
                    context = appContext,
                    userId = userId,
                    announcement = item,
                    status = AnnouncementHistoryStore.STATUS_PUSHED,
                    recordedAtMillis = itemNowMillis
                )
                // Fix 119 (Round 7 A-P3-7): the due-event is a "posted"
                // signal — a failed post must not trigger a Home refresh.
                _dueAnnouncementEvents.tryEmit(item.id)
            }
            if (posted) dispatchedCount++
        }
        dispatchedCount
    }

    fun resetForTest(context: Context) {
        AnnouncementScheduleStore.resetForTest(context)
    }
}
