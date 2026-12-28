package com.example.data

import com.example.safeGetBoolean
import com.example.safeGetLong
import com.example.safeGetString
import com.example.safeGetStringSet

import android.content.Context
import android.util.Log
import androidx.room.withTransaction
import com.example.R
import com.example.capErrorDetailText
import com.example.capErrorDetailTextOrNull
import com.example.boundedCleanedNameOrNull
import com.example.saturatingAddLong
import com.example.joinWarningsCapped
import com.example.announcements.AnnouncementItem
import com.example.announcements.AnnouncementParser
import com.example.announcements.MilestoneAnnouncementManager
import com.example.announcements.OrderedIdListStore
import com.example.data.local.AppDatabase
import com.example.data.local.CustomCounterEntity
import com.example.data.local.DailyCountEntity
import com.example.data.local.IncrementResult
import com.example.data.local.counterPushHealTarget
import com.example.data.local.healedCounterForPush
import com.example.data.local.healedCounterName
import com.example.data.local.healedDayForPush
import com.example.data.local.healedProfileForPush
import com.example.data.local.healedWriteStamp
import com.example.data.local.nameNeedsHeal
import com.example.data.local.stampNeedsHeal
import com.example.data.local.UserProfileEntity
import com.example.data.remote.FirestoreCustomCounter
import com.example.data.remote.FirestoreDailyCount
import com.example.data.remote.FirestoreUserProfile
import com.example.data.remote.OperationType
import com.example.data.remote.handleFirestoreError
import com.example.qa.runCatchingCancellable
import com.google.firebase.Firebase
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.CollectionReference
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldPath
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.QuerySnapshot
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.TimeoutException

class DuroodRepository(
    private val localDb: AppDatabase,
    private val firestore: FirebaseFirestore,
    private val auth: FirebaseAuth = Firebase.auth,
    // Fix 162 (Round 10 L3-P3-2): application context for the
    // manual-edit conflict store (SharedPreferences). Null for the
    // primary constructor (tests) — conflicts then still block within
    // one sync (re-derived from the cloud read each run), but a re-edit
    // cannot re-base without the stored cloud count.
    private val appContext: Context? = null
) {
    constructor(context: Context) : this(
        localDb = AppDatabase.getInstance(context),
        firestore = FirebaseFirestore.getInstance(
            context.applicationContext.getString(R.string.firestore_database_id)
        ),
        auth = Firebase.auth,
        appContext = context.applicationContext
    )

    private val profileDao = localDb.userProfileDao()
    private val dailyDao = localDb.dailyCountDao()
    private val customDao = localDb.customCounterDao()

    // Round 6 Area A P1: closed-system deletion. Every mutation
    // entry refuses while this account's deletion runs (persisted
    // guard, see WidgetAndFloatingBridge) — the ViewModel flag
    // alone left widget/reminder/background paths able to write
    // rows back under the uid being wiped. deleteAllUserData is
    // the one exempt path.
    private fun checkNotDeleting(userId: String) {
        val ctx = appContext ?: return
        if (com.example.widget.WidgetAndFloatingBridge
                .isDeletionInProgress(ctx, userId)
        ) {
            throw IllegalStateException(
                "Account deletion in progress — please wait."
            )
        }
    }

    /**
     * Round 16 Area A P1-2: bounded Firestore awaits in
     * the detached sync. The sync runs detached holding
     * syncMutex until it truly completes (Round 15
     * P2-2), but its Firestore awaits were UNBOUNDED —
     * one stalled get/transaction held the mutex
     * forever and delete/export/restore queued behind
     * it with no bound (hang, guard expiry, wedged UI).
     * Reads now time out plainly (cancelling a read
     * await lands nothing). Writes time out as
     * landing-unknown: the Task is registered on the
     * landing barrier, syncMutex is released only after
     * it settles (see syncWithCloud), and
     * delete/export/restore bound their mutex wait and
     * fail landing-unknown instead of hanging or racing
     * a late write.
     */
    internal suspend fun <T> com.google.android.gms.tasks.Task<T>
        .awaitBoundedSyncTask(
            timeoutMs: Long,
            phase: String,
            landingUnknown: Boolean
        ): T {
        val task = this
        val result = try {
            withTimeoutOrNull(timeoutMs) { task.await() }
        } catch (e: CancellationException) {
            if (landingUnknown && !task.isComplete) {
                registerSyncLandingBarrier(task)
            }
            throw e
        }
        if (result != null || task.isComplete) {
            return task.await()
        }
        if (landingUnknown) {
            registerSyncLandingBarrier(task)
            throw SyncLandingUnknownException(
                "$phase timed out and may still land — " +
                    "sync will finish in the background"
            )
        }
        throw TimeoutException("$phase timed out")
    }

    private suspend fun <T> com.google.android.gms.tasks.Task<T>
        .awaitSyncRead(phase: String): T =
        awaitBoundedSyncTask(
            SYNC_FIRESTORE_READ_TIMEOUT_MS, phase,
            landingUnknown = false
        )

    private suspend fun <T> com.google.android.gms.tasks.Task<T>
        .awaitSyncWrite(phase: String): T =
        awaitBoundedSyncTask(
            SYNC_FIRESTORE_WRITE_TIMEOUT_MS, phase,
            landingUnknown = true
        )

    // Round 11 Area A P2-1: a restored counter is a re-creation,
    // but that fact must NOT be encoded as baseline -1 (the
    // resolver then treated the cloud count as the baseline and
    // ate this device's unsynced taps). The baseline now comes
    // from restoreBaseline() like days, and re-creation is a
    // separate persisted marker that blocks every
    // deleted-elsewhere purge until the counter is seen in (or
    // pushed to) the cloud. Fresh createdAtMillis is kept too.
    private fun recreatedCounterPrefs() = appContext?.getSharedPreferences(
        RECREATED_COUNTER_PREFS_NAME, Context.MODE_PRIVATE
    )

    private fun markRecreatedCounters(userId: String, counterIds: Collection<String>) {
        if (counterIds.isEmpty()) return
        val editor = recreatedCounterPrefs()?.edit() ?: return
        for (id in counterIds) editor.putBoolean("$userId|$id", true)
        editor.apply()
    }

    internal fun isRecreatedCounter(userId: String, counterId: String): Boolean =
        recreatedCounterPrefs()?.safeGetBoolean("$userId|$counterId", false) == true

    private fun clearRecreatedCounter(userId: String, counterId: String) {
        recreatedCounterPrefs()?.edit()?.remove("$userId|$counterId")?.apply()
    }

    private fun clearAllRecreatedCounters(userId: String) {
        val prefs = recreatedCounterPrefs() ?: return
        val editor = prefs.edit()
        for (key in prefs.all.keys) {
            if (key.startsWith("$userId|")) editor.remove(key)
        }
        editor.apply()
    }


    /**
     * Round 17 Area A P1: idempotent delta pushes.
     *
     * A delta write that timed out landing-unknown
     * (awaitSyncWrite) registered on the landing barrier,
     * but nothing reconciled it if it DID land: the local
     * baseline never moved, the next sync's merge kept the
     * row pending (count > baseline), and the same delta
     * was incremented into the cloud a second time —
     * taps double-counted, for days and custom counters.
     *
     * Fix: every non-manual delta push carries a stamp.
     * Before the transaction, a pending-push record
     * (pushId + the snapshot count/updatedAt/baseline it
     * was claimed for) is COMMITTED to prefs; the
     * transaction writes the pushId into the cloud doc's
     * deltaPushIds map (keyed by this device, so another
     * phone's push never overwrites our stamp) in the
     * SAME update as the increment. A retry reuses the
     * recorded pushId: if the doc already carries it, the
     * delta landed — the retry writes no increment,
     * reconciles the baseline from the ORIGINAL snapshot
     * (taps since then stay pending as the remainder),
     * and clears the record. If the stamp is absent, the
     * delta provably never landed and the full current
     * delta applies under the same pushId. Process death
     * anywhere in the window is covered the same way.
     * Manual (absolute) pushes clear the record on
     * success; the stale stamp left in the doc is never
     * reused (pushIds are random per claim).
     */
    internal data class PendingDeltaPush(
        val pushId: String,
        val snapshotCount: Long,
        val snapshotUpdatedAtMillis: Long,
        val baseline: Long
    )

    private fun pendingDeltaPrefs() = appContext?.getSharedPreferences(
        PENDING_DELTA_PREFS_NAME, Context.MODE_PRIVATE
    )

    // Round 20 Area A P3-2: clears whose commit failed
    // (after the stamped immediate retry) are remembered
    // here and retried on the next pending-record access.
    // commit() updates memory even when the disk write
    // fails, so without this the record looked cleared
    // in-process while the on-disk copy survived to
    // process death and resurrected as a spent record.
    // Entries are exact keys, or a "userId|*" prefix for
    // the clear-for-user sweep, each carrying the exact
    // key->value map the failed clear meant to remove.
    // The stamp key below forces every retry editor to
    // be a REAL write — a bare re-remove of an already-
    // removed-from-memory key is a no-change commit
    // Android may report as success without ever writing
    // the map the failed commit left unwritten.
    // Round 21 Area A P2-1: the retry set + its lock and
    // deltaDeviceKeyLock live in the companion — a
    // repository is created per call site (VM, workers,
    // widget bridge, GroupManager), so per-instance
    // state serialized nothing across instances: a
    // failed clear remembered by one instance was never
    // retried by the next, and two instances could mint
    // rival device keys.
    // Round 21 Area A P3-1: retry holds pendingClearLock
    // across its commit and claim/clear take the same
    // lock, and a retry removes a key only when its
    // current value is still the exact value the failed
    // clear captured (or already absent). The old retry
    // snapshotted entries, released the lock, then
    // removed by key/prefix — a record claimed in that
    // window (same key, or any new key under the swept
    // prefix) was deleted by the retry commit, and its
    // landing-unknown delta could double-count.
    internal fun retryPendingClears() {
        val prefs = pendingDeltaPrefs() ?: return
        synchronized(pendingClearLock) {
            if (pendingClearRetries.isEmpty()) return
            val retries = pendingClearRetries.toMap()
            val editor = prefs.edit()
            for (key in pendingClearRetryRemovals(
                retries, prefs.all
            )) {
                editor.remove(key)
            }
            editor.putLong(
                KEY_PENDING_CLEAR_ATTEMPT, System.nanoTime()
            )
            if (editor.commit()) {
                // Entries whose keys now hold a newer
                // claimed value are superseded, not
                // pending: the stamped commit flushed the
                // map, and the new record stands.
                for (entry in retries.keys) {
                    pendingClearRetries.remove(entry)
                }
            }
        }
    }

    /** Remember a failed clear with the exact values it
     *  meant to remove. Caller holds pendingClearLock. */
    private fun notePendingClearRetry(
        entry: String,
        expected: Map<String, String?>
    ) {
        val merged = (pendingClearRetries[entry]
            ?: emptyMap()) + expected
        pendingClearRetries[entry] = merged
    }

    /** The already-minted device key, or null. Never
     *  mints: a stamp of ours can only exist if a key was
     *  minted and committed before it was written, so
     *  read-only paths (heal) need no mint — and must not
     *  fail a heal on a mint commit. */
    private fun existingDeltaDeviceKey(): String? =
        // Round 40 Area A F1: shape-validate, never
        // trust any non-blank stored value — a corrupt
        // mega key rode as the deltaPushIds map key on
        // every push (cloud bloat / rules failure) and
        // was never regenerated. Malformed reads as
        // absent here; deltaDeviceKey() re-mints and
        // persists over it. Generated keys have been
        // 16 lowercase hex since the stamp was
        // introduced (Round 17), so no legitimate key
        // is orphaned by the shape check.
        validDeltaDeviceKey(
            pendingDeltaPrefs()
                ?.safeGetString(KEY_DELTA_DEVICE, null)
        )

    /** Stable per-install key for the deltaPushIds map. */
    private fun deltaDeviceKey(): String =
        synchronized(deltaDeviceKeyLock) {
            val prefs = pendingDeltaPrefs()
                ?: return@synchronized "device"
            validDeltaDeviceKey(
                prefs.safeGetString(KEY_DELTA_DEVICE, null)
            )?.let { return@synchronized it }
            val generated = UUID.randomUUID().toString()
                .replace("-", "").take(16)
            // Commit: a regenerated key after process death
            // would orphan the stamp this device already
            // wrote. Round 19 Area A P3-5: honour the
            // committed boolean DIRECTLY. Round 18 checked
            // `!committed && stored == null`, but commit()
            // updates memory even when the disk write
            // fails, so getString always returned the
            // generated key and the guard never fired — the
            // non-durable key was used, process death
            // minted a new one, and the stamp under the old
            // key was orphaned (landing-unknown retry
            // double-counted). On failure refuse the push
            // like the claim path, and drop the generated
            // key from memory so a later push re-mints and
            // re-commits instead of reusing a key that was
            // never durable.
            val committed = prefs.edit()
                .putString(KEY_DELTA_DEVICE, generated)
                .commit()
            if (!deltaDeviceKeyCommitUsable(committed)) {
                if (prefs.safeGetString(KEY_DELTA_DEVICE, null) ==
                    generated
                ) {
                    prefs.edit().remove(KEY_DELTA_DEVICE).commit()
                }
                throw IllegalStateException(
                    "Could not record the sync push — please try again."
                )
            }
            generated
        }

    private fun pendingDeltaKey(
        userId: String, kind: String, id: String
    ): String = "$userId|$kind|$id"

    private fun loadPendingDeltaPush(
        userId: String, kind: String, id: String
    ): PendingDeltaPush? {
        // P3-2: a failed clear retries on access, before
        // the read — the retry editor removes the key
        // again (memory already dropped it) with a fresh
        // attempt stamp, so the on-disk copy is really
        // overwritten instead of resurrecting at death.
        retryPendingClears()
        return decodePendingDeltaPush(
            pendingDeltaPrefs()?.safeGetString(
                pendingDeltaKey(userId, kind, id), null
            )
        )
    }

    /**
     * The pending record for this row, claiming (and
     * committing) a fresh one when none stands. An
     * existing record is returned UNCHANGED — its
     * snapshot is the one the possibly-landed delta was
     * computed from, which reconciliation needs.
     */
    private fun claimPendingDeltaPush(
        userId: String,
        kind: String,
        id: String,
        snapshotCount: Long,
        snapshotUpdatedAtMillis: Long,
        baseline: Long
    ): PendingDeltaPush = synchronized(pendingClearLock) {
        // P3-1: claim under the same lock retry/clear
        // hold across their commits — a retry can never
        // interleave between this claim's commit and
        // remove the record it just wrote. The lock is
        // reentrant for loadPendingDeltaPush's retry.
        loadPendingDeltaPush(userId, kind, id)?.let { existing ->
            // A spent record must not be reused: its pushId
            // stamp is already in the cloud, so the NEXT
            // delta would look already-landed and be
            // skipped / rebased from the stale snapshot.
            // Claim fresh instead (see
            // pendingDeltaRecordReusable for the cases,
            // incl. Round 19 Area A P3-6's rebased-below-
            // snapshot clear-failure).
            if (pendingDeltaRecordReusable(
                    existing, baseline, snapshotCount
                )
            ) {
                return@synchronized existing
            }
        }
        val claimed = PendingDeltaPush(
            // Round 18 Area A P3-5: the pushId carries its
            // claim time so stamp eviction can drop the
            // OLDEST stamp first (see mergedDeltaStamps).
            pushId = newDeltaPushId(),
            snapshotCount = snapshotCount.coerceIn(0L, MAX_COUNT),
            snapshotUpdatedAtMillis = snapshotUpdatedAtMillis,
            baseline = baseline
        )
        val prefs = pendingDeltaPrefs()
        if (prefs != null) {
            val key = pendingDeltaKey(userId, kind, id)
            val encoded = encodePendingDeltaPush(claimed)
            val committed = prefs.edit()
                .putString(key, encoded)
                .commit()
            if (!pendingDeltaClaimCommitUsable(committed)) {
                // Round 20 Area A P2-1: honour the boolean
                // AND drop the record from memory, like
                // deltaDeviceKey. commit() updates memory
                // even when the disk write fails, so the
                // old throw left the non-durable record
                // standing: the retry's loadPendingDeltaPush
                // found it "reusable" and pushed under a
                // pushId that was never durable — process
                // death then lost the record and the
                // landing-unknown delta double-counted.
                // Dropping it forces the retry to claim
                // fresh and re-commit successfully before
                // any push. The removal editor carries the
                // attempt stamp so it is a real write, not
                // a no-change commit (P3-2).
                if (prefs.safeGetString(key, null) == encoded) {
                    prefs.edit()
                        .remove(key)
                        .putLong(
                            KEY_PENDING_CLEAR_ATTEMPT,
                            System.nanoTime()
                        )
                        .commit()
                }
                // Without the durable record a landing-
                // unknown write could not be recognised on
                // retry — refuse the push instead of
                // risking a double-count.
                throw IllegalStateException(
                    "Could not record the sync push — please try again."
                )
            }
        }
        claimed
    }

    // Round 18 Area A P2-2: clears COMMIT, like the
    // claim and the device key. With apply(), process
    // death could resurrect a spent record: baseline
    // 100, count 110, another phone lowers the cloud to
    // 50, the push lands 60 and rebases to 60, the clear
    // is lost, taps reach 65 — the resurrected record
    // reuses its pushId, the stamp is present, and the
    // landed-already reconcile from the stale snapshot
    // (110) rebases 65 back to 60. Taps eaten. One retry
    // on commit failure (endAccountDeletion's pattern);
    // a still-failing clear leaves the record for the
    // claim path's spent-record check.
    private fun clearPendingDeltaPush(
        userId: String, kind: String, id: String
    ) = synchronized(pendingClearLock) {
        val prefs = pendingDeltaPrefs()
            ?: return@synchronized
        val key = pendingDeltaKey(userId, kind, id)
        // P3-1: exact value this clear means to remove,
        // captured before the first attempt drops it
        // from memory.
        val expected = mapOf(
            key to prefs.safeGetString(key, null)
        )
        // P3-2: every attempt carries a fresh stamp, so
        // the retry is a real write even though the first
        // failed commit already removed the key from
        // memory (a bare re-remove is a no-change commit
        // that can report success without writing). A
        // still-failing clear is remembered and retried
        // on the next pending-record access.
        fun clearOnce(): Boolean = prefs.edit()
            .remove(key)
            .putLong(
                KEY_PENDING_CLEAR_ATTEMPT, System.nanoTime()
            )
            .commit()
        if (!clearOnce() && !clearOnce()) {
            notePendingClearRetry(key, expected)
        }
    }

    /** Restore/delete: no stamp from before may skip a
     *  delta the restored/recreated rows still owe. */
    internal fun clearPendingDeltaPushesForUser(
        userId: String
    ) = synchronized(pendingClearLock) {
        val prefs = pendingDeltaPrefs()
            ?: return@synchronized
        // P3-1: exact keys+values this sweep means to
        // remove — a record claimed under this prefix
        // after a failed sweep is not the retry's to
        // delete.
        val expected = prefs.all.entries
            .filter { it.key.startsWith("$userId|") }
            .associate {
                it.key to (it.value as? String)
            }
        fun clearOnce(): Boolean {
            val editor = prefs.edit()
            for (key in expected.keys) {
                editor.remove(key)
            }
            // P2-2: commit (see clearPendingDeltaPush).
            // P3-2: stamped, so a retry after a failed
            // commit (memory already swept) still writes,
            // and a no-match sweep is not a false success
            // that leaves an earlier failed map unwritten.
            editor.putLong(
                KEY_PENDING_CLEAR_ATTEMPT, System.nanoTime()
            )
            return editor.commit()
        }
        if (!clearOnce() && !clearOnce()) {
            notePendingClearRetry("$userId|*", expected)
        }
    }

    // Round 11 Area A P3-2/P3-3: a sync that succeeds overall
    // but skips work (malformed cloud doc that cannot be safely
    // healed, cloud counters past the cap) must say so instead
    // of reporting plain success while rows stay pending
    // forever. Persisted per user so a background SyncWorker's
    // warning surfaces in Settings; cleared by a clean sync.
    private fun setSyncWarning(userId: String, warning: String?) {
        val prefs = appContext?.getSharedPreferences(
            SYNC_WARNING_PREFS_NAME, Context.MODE_PRIVATE
        ) ?: return
        // Round 37 Area A F1: cap on write too, so a
        // joined multi-warning string cannot persist
        // unbounded; peek caps again for legacy values
        // written before this bound existed.
        val capped = capErrorDetailTextOrNull(warning)
        if (capped == null) {
            prefs.edit().remove(userId).apply()
        } else {
            prefs.edit().putString(userId, capped).apply()
        }
    }

    fun peekSyncWarning(userId: String): String? =
        capErrorDetailTextOrNull(
            appContext
                ?.getSharedPreferences(
                    SYNC_WARNING_PREFS_NAME,
                    Context.MODE_PRIVATE
                )
                ?.safeGetString(userId, null)
        )

    private fun requireUserId(): String {
        return auth.currentUser?.uid
            ?: throw IllegalStateException("User must be signed in before accessing Firestore.")
    }

    // Quota fix (28 Dec 2026): last-full-history-fetch
    // stamp per user and last announcement full-sweep
    // stamp (global — announcements are not per-user).
    // No appContext (tests) reads as "never", which
    // fails safe toward the old full behaviour.
    private fun quotaSyncPrefs() = appContext?.getSharedPreferences(
        QUOTA_SYNC_PREFS_NAME, Context.MODE_PRIVATE
    )

    private fun lastFullHistoryFetchMillis(uid: String): Long =
        quotaSyncPrefs()?.safeGetLong("full_history|$uid", 0L) ?: 0L

    private fun stampFullHistoryFetch(uid: String, nowMillis: Long) {
        quotaSyncPrefs()?.edit()
            ?.putLong("full_history|$uid", nowMillis)?.apply()
    }

    private fun lastAnnouncementFullSweepMillis(): Long =
        quotaSyncPrefs()?.safeGetLong("announcement_sweep", 0L) ?: 0L

    private fun stampAnnouncementFullSweep(nowMillis: Long) {
        quotaSyncPrefs()?.edit()
            ?.putLong("announcement_sweep", nowMillis)?.apply()
    }

    // Round 9 Area A P1: cross-device delete vs sync. The
    // tombstone was checked once at sync start; a delete on
    // another device landing mid-sync was then overwritten by
    // the day/counter pushes, and the create-profile blind
    // set() erased the tombstone itself (resurrecting the
    // account). Every push transaction now reads the profile
    // doc inside the transaction (a tombstone landing mid-tx
    // forces a retry that sees it), profile create/update go
    // through guarded transactions, and each push phase
    // re-checks on the server before it starts.
    private fun isTombstoneSnap(
        snap: com.google.firebase.firestore.DocumentSnapshot
    ): Boolean = snap.exists() &&
        runCatching { snap.getBoolean("deleted") }.getOrNull() == true

    private fun deletedAccountException() =
        IllegalStateException(ACCOUNT_DELETED_ON_ANOTHER_DEVICE_MESSAGE)

    /**
     * Round 45 Area A F1: persist the pre-push heal
     * of one pending day/counter row BEFORE the
     * push snapshot is taken, compare-and-upsert
     * against the fresh row so a tap/edit landing
     * in between (itself DAO-healed) is never
     * overwritten. Returns the row to push.
     */
    private suspend fun healDayRowForPush(
        day: DailyCountEntity
    ): DailyCountEntity {
        val fresh = dailyDao.getDay(day.userId, day.dateKey)
            ?: return healedDayForPush(day)
        val healed = healedDayForPush(fresh)
        if (healed == fresh) return fresh
        return if (dailyDao.upsertDayIfUnchanged(fresh, healed)) {
            healed
        } else {
            dailyDao.getDay(day.userId, day.dateKey) ?: healed
        }
    }

    /** Null = skip the push entirely (Round 46
     *  Area A F3): the fresh row is another
     *  account's or gone — see counterPushHealTarget.
     *  The old code returned the fresh row on an
     *  owner mismatch and the caller pushed the
     *  other account's counter under this uid. */
    private suspend fun healCounterRowForPush(
        counter: CustomCounterEntity
    ): CustomCounterEntity? {
        val fresh = counterPushHealTarget(
            counter, customDao.getCounter(counter.id)
        ) ?: return null
        val healed = healedCounterForPush(fresh)
        if (healed == fresh) return fresh
        if (customDao.upsertCounterIfUnchanged(fresh, healed)) {
            return healed
        }
        // Changed under us: re-judge the owner before
        // handing anything to the push.
        return counterPushHealTarget(
            counter, customDao.getCounter(counter.id)
        )
    }

    /** Heal every pending day before the manual /
     *  merge / pending push phases read their
     *  snapshots — a local-only pending row bypasses
     *  the merge loop entirely and used to push its
     *  raw corrupt fields straight into a rules
     *  rejection that wedged the whole chunk. */
    private suspend fun healPendingDaysForPush(uid: String) {
        for (day in dailyDao.getPendingDays(uid)) {
            healDayRowForPush(day)
        }
    }

    private suspend fun healPendingCountersForPush(uid: String) {
        for (counter in customDao.getPendingCounters(uid)) {
            if (!counter.isDeleted) {
                healCounterRowForPush(counter)
            }
        }
    }

    private suspend fun assertProfileNotTombstoned(uid: String) {
        val profileRef = firestore.collection("users").document(uid)
        val snap = try {
            profileRef.get(Source.SERVER)
                .awaitSyncRead("tombstone check")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.GET, profileRef.path, auth)
            throw e
        }
        if (isTombstoneSnap(snap)) throw deletedAccountException()
    }

    /** Create/merge the profile only if it is not a tombstone,
     *  atomically: the read and the write share one transaction,
     *  so a tombstone landing in between retries and is seen.
     *  Merge (not blind set) preserves fields this payload does
     *  not carry. */
    private suspend fun createProfileGuarded(
        uid: String,
        payload: Map<String, Any>
    ) {
        val profileRef = firestore.collection("users").document(uid)
        var tombstoned = false
        firestore.runTransaction { tx ->
            val snap = tx.get(profileRef)
            tombstoned = isTombstoneSnap(snap)
            if (!tombstoned) {
                // Round 46 Area A F1: a doc that
                // appeared since the fetch may be
                // type-valid but rules-invalid
                // (deleted non-bool, future createdAt,
                // mismatched userId) — judge the fresh
                // snap and ride the repair, or the
                // merge is denied whole-doc forever.
                val repair = if (snap.exists()) {
                    cloudProfileRepairFields(snap.data, uid)
                } else {
                    emptyMap()
                }
                tx.set(
                    profileRef,
                    withCloudRepair(payload, repair),
                    SetOptions.merge()
                )
            }
            null
        }.awaitSyncWrite("profile create")
        if (tombstoned) throw deletedAccountException()
    }

    /** Update the profile only if it still exists and is not a
     *  tombstone, atomically (see createProfileGuarded). A doc
     *  that vanished mid-sync was deleted on another device. */
    private suspend fun updateProfileGuarded(
        uid: String,
        payload: Map<String, Any>
    ) {
        val profileRef = firestore.collection("users").document(uid)
        var gone = false
        firestore.runTransaction { tx ->
            val snap = tx.get(profileRef)
            gone = !snap.exists() || isTombstoneSnap(snap)
            if (!gone) {
                // Round 46 Area A F1: judge the fresh
                // snap whole-doc and ride the repair
                // for fields this payload does not
                // write (deleted/deletedAtMillis,
                // userId, createdAt) — leaving them
                // damaged denied every profile update.
                tx.update(
                    profileRef,
                    withCloudRepair(
                        payload,
                        cloudProfileRepairFields(
                            snap.data, uid
                        )
                    )
                )
            }
            null
        }.awaitSyncWrite("profile update")
        if (gone) throw deletedAccountException()
    }

    /**
     * Round 14 Area A P2-1: heal a malformed / no-setup
     * cloud profile inside ONE transaction against the
     * FRESH cloud doc. The old heal computed a whole-row
     * payload from the sync-start snapshots and pushed it
     * through a tombstone-only transaction — a newer
     * field written by another phone between the fetch
     * and the heal (or already sitting salvageable in the
     * damaged doc) was overwritten by this phone's stale
     * row. Here the salvage + per-field stamp merge
     * (mergeMalformedProfileHeal) runs on the
     * in-transaction snapshot, so a concurrent write
     * retries the transaction and is merged, not
     * clobbered. Returns the merged profile that was
     * written. A vanished / tombstoned doc throws the
     * deleted-account refusal, like updateProfileGuarded.
     */
    private suspend fun healMalformedProfileGuarded(
        uid: String,
        local: UserProfileEntity
    ): UserProfileEntity {
        val profileRef = firestore.collection("users").document(uid)
        var gone = false
        var merged: UserProfileEntity? = null
        firestore.runTransaction { tx ->
            val snap = tx.get(profileRef)
            gone = !snap.exists() || isTombstoneSnap(snap)
            if (!gone) {
                val heal = mergeMalformedProfileHeal(
                    rawLocal = local,
                    cloud = salvageCloudProfile(snap.data)
                )
                merged = heal
                val payload = mutableMapOf<String, Any>(
                    "userId" to uid,
                    "startedAtMillis" to heal.startedAtMillis.coerceAtLeast(0L),
                    "displayName" to cleanProfileName(heal.displayName),
                    "dailyTarget" to heal.dailyTarget.coerceIn(1, 10_000_000).toLong(),
                    "setupCompleted" to true,
                    "reminder1Hour" to heal.reminder1Hour.coerceIn(0, 23).toLong(),
                    "reminder1Minute" to heal.reminder1Minute.coerceIn(0, 59).toLong(),
                    "reminder2Hour" to heal.reminder2Hour.coerceIn(0, 23).toLong(),
                    "reminder2Minute" to heal.reminder2Minute.coerceIn(0, 59).toLong(),
                    "remindersEnabled" to heal.remindersEnabled,
                    "themeMode" to heal.themeMode,
                    "displayNameUpdatedAtMillis" to
                        heal.displayNameUpdatedAtMillis.coerceAtLeast(0L),
                    "dailyTargetUpdatedAtMillis" to
                        heal.dailyTargetUpdatedAtMillis.coerceAtLeast(0L),
                    "remindersUpdatedAtMillis" to
                        heal.remindersUpdatedAtMillis.coerceAtLeast(0L),
                    "themeUpdatedAtMillis" to
                        heal.themeUpdatedAtMillis.coerceAtLeast(0L),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                // Round 46 Area A F1: whole-doc repair
                // rides the heal — a missing /
                // non-timestamp / FUTURE createdAt is
                // re-stamped (the old check missed the
                // future shape and the heal itself was
                // denied), and a non-bool deleted /
                // negative deletedAtMillis / mismatched
                // userId is repaired instead of denying
                // the heal whole-doc forever.
                tx.update(
                    profileRef,
                    withCloudRepair(
                        payload,
                        cloudProfileRepairFields(
                            snap.data, uid
                        )
                    )
                )
            }
            null
        }.awaitSyncWrite("profile heal")
        if (gone) throw deletedAccountException()
        return merged ?: local
    }

    fun observeProfile(userId: String): Flow<UserProfileEntity?> = profileDao.observeProfile(userId)

    fun observeAllDays(userId: String): Flow<List<DailyCountEntity>> = dailyDao.observeAllDays(userId)
fun observeRecentDays(userId: String, limit: Int): Flow<List<DailyCountEntity>> = dailyDao.observeRecentDays(userId, limit)

    fun observeTotalCount(userId: String): Flow<Long> = dailyDao.observeTotalCount(userId)

    fun observeDayCount(userId: String, dateKey: String): Flow<Long> = dailyDao.observeDayCount(userId, dateKey)

    fun observeHasPendingSync(userId: String): Flow<Boolean> = dailyDao.observeHasPendingSync(userId)

    fun observePendingDaysCount(userId: String): Flow<Int> = dailyDao.observePendingDaysCount(userId)

    fun observePendingDuroodTotal(userId: String): Flow<Long> = dailyDao.observePendingDuroodTotal(userId)

    fun observeCustomCounters(userId: String): Flow<List<CustomCounterEntity>> =
        customDao.observeActiveCounters(userId)

    fun observeCustomCounter(counterId: String): Flow<CustomCounterEntity?> =
        customDao.observeCounter(counterId)

    suspend fun getProfileOnce(userId: String): UserProfileEntity? = profileDao.getProfile(userId)

    suspend fun getDayCountOnce(userId: String, dateKey: String): Long =
        dailyDao.getDay(userId, dateKey)?.count ?: 0L

    suspend fun hasLocalExistingData(userId: String): Boolean {
        val profile = profileDao.getProfile(userId)
        if (profile != null && profile.setupCompleted) return true
        if (dailyDao.hasAnyDay(userId)) return true
        if (customDao.hasAnyActiveCounter(userId)) return true
        return false
    }

    suspend fun ensureLocalProfile(userId: String, fallbackName: String) {
        checkNotDeleting(userId)
        // Round 5 Area A P2: insert-if-absent in one statement —
        // the read-then-upsert could overwrite a profile created
        // (and edited) between the check and the write.
        val cleanName = cleanProfileName(fallbackName)
        profileDao.insertProfileIfAbsent(
            UserProfileEntity(
                userId = userId,
                displayName = cleanName,
                dailyTarget = DEFAULT_DAILY_TARGET,
                setupCompleted = false,
                pendingSync = false,
                updatedAtMillis = System.currentTimeMillis()
            )
        )
    }

    suspend fun ensureExistingAccountSetupCompleted(
        userId: String,
        fallbackName: String,
        accountCreatedAtMillis: Long = 0L
    ) {
        checkNotDeleting(userId)
        val existing = profileDao.getProfile(userId)
        val earliestDayMillis = getEarliestLocalDayMillis(userId)
        val now = System.currentTimeMillis()
        val preservedStartedAt = listOfNotNull(
            existing?.startedAtMillis?.takeIf { it > 0L },
            earliestDayMillis?.takeIf { it > 0L },
            accountCreatedAtMillis.takeIf { it > 0L }
        ).minOrNull() ?: now

        if (existing != null && existing.setupCompleted) {
            // Round 5 Area A P2: atomic field update — touches
            // startedAtMillis only, so a Settings edit landing at
            // the same moment survives (Fix 135's fresh-read copy
            // still raced the write itself).
            profileDao.updateStartedAtIfEarlier(userId, preservedStartedAt)
            return
        }

        // Round 5 Area A P2: the setup-completion read + upsert run
        // in ONE Room transaction, so a concurrent field edit
        // cannot land between them and be overwritten by the copy.
        localDb.withTransaction {
        val freshExisting = profileDao.getProfile(userId)
        if (freshExisting != null && freshExisting.setupCompleted) {
            // Setup completed concurrently — only the startedAt
            // pull-earlier applies, never a full-row overwrite.
            profileDao.updateStartedAtIfEarlier(userId, preservedStartedAt)
            return@withTransaction
        }
        val cleanName = cleanProfileName(
            freshExisting?.displayName
                ?.takeIf { it.isNotBlank() && it != "Friend" }
                ?: fallbackName.trim()
                    .ifBlank { freshExisting?.displayName ?: "Friend" }
        )
        val target = freshExisting?.dailyTarget?.takeIf { it > 0 } ?: DEFAULT_DAILY_TARGET

        val updated = (freshExisting ?: UserProfileEntity(userId = userId, displayName = cleanName)).copy(
            displayName = cleanName,
            dailyTarget = target.coerceIn(1, ONE_CRORE.toInt()),
            setupCompleted = true,
            startedAtMillis = preservedStartedAt,
            pendingSync = true,
            updatedAtMillis = now,
            // Round 7 Area A P2: no fabricated stamps — this
            // path edits no field, so keep existing evidence
            // (or none); stamping completion time made every
            // field look just-edited and beat genuine edits
            // from another phone in the field merge.
            displayNameUpdatedAtMillis =
                freshExisting?.displayNameUpdatedAtMillis ?: 0L,
            dailyTargetUpdatedAtMillis =
                freshExisting?.dailyTargetUpdatedAtMillis ?: 0L,
            remindersUpdatedAtMillis =
                freshExisting?.remindersUpdatedAtMillis ?: 0L,
            themeUpdatedAtMillis =
                freshExisting?.themeUpdatedAtMillis ?: 0L
        )
        profileDao.upsertProfile(updated)
        }
    }

    /** Round 56 Area A F2: false when neither the
     *  entered name nor an existing profile name is
     *  speakable — setup does NOT complete behind an
     *  invisible-only name (no fabricated "Friend",
     *  no false success); the dialog keeps the input
     *  and shows the name error. */
    suspend fun completeSetup(
        userId: String,
        displayName: String,
        dailyTarget: Int,
        fallbackStartedAtMillis: Long = 0L
    ): Boolean {
        checkNotDeleting(userId)
        // Round 5 Area A P2: read + upsert in one transaction
        // (see ensureExistingAccountSetupCompleted).
        return localDb.withTransaction {
        val existing = profileDao.getProfile(userId)
        val cleanName = boundedCleanNameOrNull(displayName)
            ?: existing?.displayName
                ?.let { boundedCleanNameOrNull(it) }
            ?: return@withTransaction false
        val clampedTarget = dailyTarget.coerceIn(1, ONE_CRORE.toInt())
        val earliestDayMillis = getEarliestLocalDayMillis(userId)
        val now = System.currentTimeMillis()
        val preservedStartedAt = listOfNotNull(
            existing?.startedAtMillis?.takeIf { it > 0L },
            earliestDayMillis?.takeIf { it > 0L },
            fallbackStartedAtMillis.takeIf { it > 0L }
        ).minOrNull() ?: now

        val updated = (existing ?: UserProfileEntity(userId = userId, displayName = cleanName)).copy(
            displayName = cleanName,
            dailyTarget = clampedTarget,
            setupCompleted = true,
            startedAtMillis = preservedStartedAt,
            pendingSync = true,
            updatedAtMillis = now,
            // Name/target are entered here — stamp them.
            // Reminders/theme are not edited by setup: keep
            // their evidence, never fabricate a stamp.
            displayNameUpdatedAtMillis = now,
            dailyTargetUpdatedAtMillis = now,
            remindersUpdatedAtMillis =
                existing?.remindersUpdatedAtMillis ?: 0L,
            themeUpdatedAtMillis =
                existing?.themeUpdatedAtMillis ?: 0L
        )
        profileDao.upsertProfile(updated)
        true
        }
    }

    private suspend fun getEarliestLocalDayMillis(userId: String): Long? =
        parseEarliestDateKeyMillis(
            // Round 55 Area A F1: the DAO MIN judges
            // valid keys only (same +2d future
            // allowance as BackupCodec.isValidDateKey),
            // so a corrupt first-sorting key cannot
            // shadow the real earliest day.
            dailyDao.getEarliestDateKey(
                userId,
                BackupCodec.maxValidDateKey()
            )
        )

    suspend fun updatePlan(userId: String, dailyTarget: Int) {
        checkNotDeleting(userId)
        // Round 5 Area A P2: atomic field update (see Daos).
        profileDao.updatePlanFields(
            userId, dailyTarget.coerceIn(1, ONE_CRORE.toInt()),
            System.currentTimeMillis()
        )
    }

    /** Round 56 Area A F2: true only when a real
     *  (speakable) name was saved — an invisible-only
     *  name saves nothing and the caller must not
     *  report "Name updated" for it. */
    suspend fun updateDisplayName(
        userId: String,
        displayName: String
    ): Boolean {
        checkNotDeleting(userId)
        val cleanName = boundedCleanNameOrNull(displayName)
            ?: return false
        return profileDao.updateDisplayNameField(
            userId, cleanName, System.currentTimeMillis()
        ) > 0
    }

    suspend fun updateReminders(
        userId: String,
        enabled: Boolean,
        r1Hour: Int,
        r1Minute: Int,
        r2Hour: Int,
        r2Minute: Int
    ) {
        checkNotDeleting(userId)
        profileDao.updateReminderFields(
            userId, enabled,
            r1Hour.coerceIn(0, 23), r1Minute.coerceIn(0, 59),
            r2Hour.coerceIn(0, 23), r2Minute.coerceIn(0, 59),
            System.currentTimeMillis()
        )
    }

    /**
     * Returns how much was actually added (Round 28
     * Area A F10): 0 at the 100M cap, partial near it —
     * callers must not sync/vibrate/report success for
     * the part the cap ate.
     */
    suspend fun incrementCount(userId: String, dateKey: String = LocalDate.now().toString(), delta: Long): Long =
        incrementCountResult(userId, dateKey, delta).added

    /** Round 44 Area A F3: [incrementCount] plus
     *  whether a pending row was written (a
     *  zero-added corrupt-row heal), so callers
     *  enqueue sync for the heal. */
    suspend fun incrementCountResult(userId: String, dateKey: String = LocalDate.now().toString(), delta: Long): IncrementResult {
        checkNotDeleting(userId)
        if (delta <= 0L) return IncrementResult(0L, false)
        // R4-C9: stamp the day with the target in force now, so History judges
        // this day by its own target even if the user changes it later.
        val target = profileDao.getProfile(userId)?.dailyTarget?.takeIf { it > 0 }
            ?: DEFAULT_DAILY_TARGET
        return dailyDao.incrementDayResult(userId, dateKey, delta, System.currentTimeMillis(), target = target)
    }

    suspend fun setDayCount(userId: String, dateKey: String, newCount: Long) {
        checkNotDeleting(userId)
        // Round 4 Area A P3: stamp the target in force now when the
        // logged (possibly past) date has none recorded.
        val target = profileDao.getProfile(userId)?.dailyTarget?.takeIf { it > 0 }
            ?: DEFAULT_DAILY_TARGET
        dailyDao.setDayCount(userId, dateKey, newCount, System.currentTimeMillis(), target = target)
        // Fix 162: a re-edit of a conflict-blocked day re-bases it — see
        // rebaseConflictBlockedDay.
        rebaseConflictBlockedDay(userId, dateKey)
    }

    suspend fun adjustDayCount(userId: String, dateKey: String, delta: Long) {
        checkNotDeleting(userId)
        // Round 4 Area A P3: same past-date target stamp as setDayCount.
        val target = profileDao.getProfile(userId)?.dailyTarget?.takeIf { it > 0 }
            ?: DEFAULT_DAILY_TARGET
        dailyDao.adjustDay(userId, dateKey, delta, System.currentTimeMillis(), target = target)
        // Fix 162: a re-edit of a conflict-blocked day re-bases it — see
        // rebaseConflictBlockedDay.
        rebaseConflictBlockedDay(userId, dateKey)
    }

    suspend fun createCustomCounter(userId: String, name: String, targetCount: Long): String {
        checkNotDeleting(userId)
        val cleanName = boundedCleanNameOrNull(name).orEmpty()
        require(cleanName.isNotBlank()) { "Counter name cannot be empty." }
        val clampedTarget = targetCount.coerceIn(1L, 100_000_000L)
        val id = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        // Round 10 Area A P3-5: creation was uncapped while backup
        // export hard-fails above MAX_BACKUP_COUNTERS — a user who
        // created 1,001 counters could never export a backup.
        // Cap creation at the same limit.
        // Round 12 Area A P3-4: insert through the atomic
        // count-check DAO method shared with the cloud pull,
        // so a create racing a pull insert cannot pass the
        // cap on a stale count.
        val inserted = customDao.insertCounterIfUnderCap(
            CustomCounterEntity(
                id = id,
                userId = userId,
                name = cleanName,
                targetCount = clampedTarget,
                currentCount = 0L,
                pendingSync = true,
                isManualEdit = false,
                isDeleted = false,
                createdAtMillis = now,
                updatedAtMillis = now,
                metadataPendingSync = true
            ),
            MAX_CUSTOM_COUNTERS
        )
        if (inserted != 1) {
            throw IllegalStateException(
                "You have reached the limit of " +
                    "${MAX_CUSTOM_COUNTERS} custom counters. " +
                    "Delete a counter before creating a new one."
            )
        }
        return id
    }

    /** Actually-added amount — see [incrementCount]. */
    suspend fun incrementCustomCounter(userId: String, counterId: String, delta: Long): Long =
        incrementCustomCounterResult(userId, counterId, delta).added

    /** Round 44 Area A F3: custom twin of
     *  [incrementCountResult]. */
    suspend fun incrementCustomCounterResult(userId: String, counterId: String, delta: Long): IncrementResult {
        checkNotDeleting(userId)
        if (delta <= 0L) return IncrementResult(0L, false)
        return customDao.incrementCounterResult(userId, counterId, delta, System.currentTimeMillis())
    }

    suspend fun updateCustomCounterDetails(
        userId: String,
        counterId: String,
        name: String,
        targetCount: Long,
        currentCount: Long
    ) {
        checkNotDeleting(userId)
        // Fix R2-U-P3-2: the read + upsert now run inside one DAO
        // transaction, so a tap landing mid-save cannot be lost.
        customDao.updateCounterDetails(
            userId, counterId, name, targetCount, currentCount, System.currentTimeMillis()
        )
        // Round 4 Area A P2: re-editing a conflict-blocked counter
        // re-bases it (twin of rebaseConflictBlockedDay).
        rebaseConflictBlockedCounter(userId, counterId)
    }

    /** R3-P2-35: apply a signed delta to a custom counter's count (positive
     * or negative), clamped at zero — mirroring incrementCounter but
     * allowing the user to lower the count. Used by onUpdateCustomCounter so
     * an edit dialog's stale absolute count cannot overwrite taps made
     * while it was open. */
    suspend fun adjustCustomCounter(userId: String, counterId: String, delta: Long) {
        checkNotDeleting(userId)
        // Fix R2-U-P3-2: atomic DAO transaction (see Daos.adjustCounter).
        customDao.adjustCounter(userId, counterId, delta, System.currentTimeMillis())
        // Round 4 Area A P2: same conflict re-base as above.
        rebaseConflictBlockedCounter(userId, counterId)
    }

    /** R3-P2-35: set only a custom counter's name/target, leaving the live
     * count untouched. */
    suspend fun updateCustomCounterMeta(
        userId: String,
        counterId: String,
        name: String,
        targetCount: Long
    ) {
        checkNotDeleting(userId)
        // Fix R2-U-P3-2: the read + upsert now run inside one DAO
        // transaction, so a tap landing mid-save cannot be lost.
        customDao.updateCounterMeta(
            userId, counterId, name, targetCount, System.currentTimeMillis()
        )
        // Round 5 Area A P2: a meta re-edit also re-bases a
        // conflict-blocked counter. The edit dialog's same-count
        // re-assert (delta 0) reaches only this path — adjust is
        // skipped — so without this the block never cleared and
        // the user's deliberate re-edit stayed un-uploaded forever.
        rebaseConflictBlockedCounter(userId, counterId)
    }

    suspend fun deleteCustomCounter(userId: String, counterId: String) {
        checkNotDeleting(userId)
        // Round 5 Area A P2: atomic mark-deleted (see Daos).
        customDao.markCounterDeleted(userId, counterId, System.currentTimeMillis())
        // Round 6 Area A P3: a conflict block for the deleted
        // counter must not survive it — the queued "not uploaded"
        // message surfaced for a counter that no longer exists,
        // and the persisted block leaked forever.
        clearManualEditConflict(userId, counterConflictKey(counterId))
        // Round 11 Area A P2-1: deleting a restored counter
        // ends its re-creation protection.
        clearRecreatedCounter(userId, counterId)
        // Round 18 Area A P3-6: a deleted counter's pending
        // delta record must not outlive it — a recreated
        // counter reusing the id would inherit the stamp
        // skip and eat its first delta.
        clearPendingDeltaPush(userId, DELTA_KIND_COUNTER, counterId)
    }

    /** Round 46 Area A F2: export result — the JSON
     *  plus honest warnings for quarantined
     *  invalid-identity rows left out of the backup
     *  (they stay on the phone; see
     *  BackupCodec.encodeWithOutcome). */
    data class ExportOutcome(
        val json: String,
        val warnings: List<String> = emptyList()
    )

    suspend fun exportBackupJson(
        userId: String,
        groupJson: List<JSONObject> = emptyList(),
        groupDailyLedger: Map<String, Map<String, Long>> = emptyMap()
    ): String = exportBackupJsonWithWarnings(
        userId, groupJson, groupDailyLedger
    ).json

    suspend fun exportBackupJsonWithWarnings(
        userId: String,
        // Round 1 P1-3: groups as raw JSON (GroupRepository.encodeGroupForBackup).
        // The caller (MainViewModel) supplies them; the repository stays free
        // of the groups store.
        groupJson: List<JSONObject> = emptyList(),
        // Fix 322 Step 7: the group daily ledger (groupId -> dateKey ->
        // count), supplied by the caller the same way as the groups.
        groupDailyLedger: Map<String, Map<String, Long>> = emptyMap()
    ): ExportOutcome {
        // Round 16 Area A P1-2: bounded mutex wait — a
        // detached sync whose write landing is unknown
        // holds the mutex until it settles; export must
        // fail retryable, never hang behind it.
        if (!tryAcquireMutexBounded(syncMutex, SYNC_MUTEX_WAIT_MS)) {
            throw SyncLandingUnknownException(
                "Sync is still finishing — please retry export in a moment."
            )
        }
        try {
        checkNotDeleting(userId)
        // Round 4 Area A P1/P2: export runs under the same mutex as
        // sync/restore/delete — an export racing a delete could read
        // the profile before the wipe and the days after it (or hand
        // back a resurrectable backup of a just-deleted account), and
        // an export racing a sync merged half-pushed baselines. The
        // three reads also run in ONE Room transaction, so the backup
        // is a single consistent snapshot, not three instants.
        val (profile, days, counters) = localDb.withTransaction {
            Triple(
                profileDao.getProfile(userId),
                dailyDao.getAllDays(userId),
                customDao.getActiveCounters(userId)
            )
        }
        // Round 46 Area A F2: invalid-identity rows
        // are left out with a warning instead of
        // failing the whole export forever; every
        // other corrupt field still fails loudly.
        val outcome = BackupCodec.encodeWithOutcome(
            profile, days, counters, groupJson,
            groupDailyLedger
        )
        // Restore-test gate on export: guarantee exported backup is valid and round-trip restorable
        BackupCodec.verifyBackupRoundTrip(outcome.json)
            .getOrThrow()
        val warnings = listOfNotNull(
            invalidIdentityWarning(
                "day", outcome.skippedInvalidDays
            ),
            invalidIdentityWarning(
                "counter", outcome.skippedInvalidCounters
            ),
            // Round 63 Area A F11: negative
            // group-ledger days skipped at
            // encode warn like the other
            // invalid-identity skips.
            invalidIdentityWarning(
                "group history day",
                outcome.skippedInvalidLedgerDays
            )
        )
        return ExportOutcome(outcome.json, warnings)
        } finally {
            syncMutex.unlock()
        }
    }

    // Round 1 P1-3: groupsJson carries the backup's groups as raw JSON — the
    // caller (MainViewModel) decodes them via GroupRepository and merges them
    // into the groups store, since this repository owns no groups context.
    // Fix 322 Step 7: groupDailyLedger carries the backup's group daily
    // ledger the same way (groupId -> dateKey -> count).
    data class RestoreOutcome(
        val restoredItems: Int,
        val skippedEntries: Int,
        val groupsJson: List<JSONObject> = emptyList(),
        val groupDailyLedger: Map<String, Map<String, Long>> = emptyMap(),
        // Round 6 Area A P2: set when the backup was older than
        // local data and some backup values were NOT applied
        // (stale profile fields / reductions) — the user is told
        // instead of silently keeping either side.
        // Round 39 Area A F5: a LIST, not one joined
        // string — joining here forced the banner
        // composition to truncate the second warning
        // mid-word. The composer joins whole-or-
        // summarized within its budget.
        val warnings: List<String> = emptyList()
    )

    suspend fun restoreBackupJson(
        userId: String, jsonText: String
    ): Result<RestoreOutcome> {
        // Round 3 Area A P2-3: restore runs under the same mutex as
        // sync. Restoring mid-sync raced the merge/push snapshots —
        // restored rows could be overwritten by the merge or pushed
        // with a stale baseline. Restore waits for the in-flight sync
        // instead. Round 16 Area A P1-2: that wait is BOUNDED —
        // a detached sync with landing-unknown writes holds the
        // mutex until they settle, and restore must fail
        // retryable instead of hanging behind it.
        if (!tryAcquireMutexBounded(syncMutex, SYNC_MUTEX_WAIT_MS)) {
            return Result.failure(
                SyncLandingUnknownException(
                    "Sync is still finishing — please retry restore in a moment."
                )
            )
        }
        return try {
            val outcome = restoreBackupJsonLocked(userId, jsonText)
            // Round 17 Area A P1: restored counts/baselines
            // supersede any pending delta-push record — a
            // pre-restore stamp must not skip a delta the
            // restored rows still owe.
            if (outcome.isSuccess) {
                clearPendingDeltaPushesForUser(userId)
            }
            outcome
        } finally {
            syncMutex.unlock()
        }
    }

    private suspend fun restoreBackupJsonLocked(userId: String, jsonText: String): Result<RestoreOutcome> {
        return try {
            checkNotDeleting(userId)
            // 1. Pre-restore verification gate: verify backup file decodes and round-trips cleanly
            val payload = BackupCodec.verifyBackupRoundTrip(jsonText).getOrElse { err ->
                return Result.failure(err)
            }
            // Round 4 Area A P3: an EMPTY backup (recognised shell, no
            // profile/days/counters/groups) must not complete setup —
            // restoring one used to create a "Friend" profile with
            // setupCompleted=true, skipping Setup entirely.
            val hasBackupContent = payload.displayName != null ||
                payload.dailyTarget != null || payload.startedAtMillis != null ||
                payload.days.isNotEmpty() || payload.customCounters.isNotEmpty() ||
                payload.groups.isNotEmpty() || payload.groupDailyLedger.isNotEmpty()
            if (!hasBackupContent) {
                return Result.failure(
                    IllegalArgumentException("Backup file is empty — nothing to restore.")
                )
            }
            // Round 5 Area A P3: a GROUPS-ONLY backup (no profile,
            // days or counters) restores its groups but must not
            // complete setup — it used to create a "Friend" profile
            // with setupCompleted=true, skipping Setup entirely,
            // exactly like the empty backup Round 4 fixed.
            val hasPersonalContent = payload.displayName != null ||
                payload.dailyTarget != null || payload.startedAtMillis != null ||
                payload.days.isNotEmpty() || payload.customCounters.isNotEmpty()
            var staleBackupKeptLocal = false
            // Restore atomicity: profile + all days + all counters land in ONE
            // Room transaction. Before, a kill or a DAO failure mid-restore
            // left the DB half-restored (profile merged, only some days).
            // The counters/expected maps stay declared OUTSIDE the
            // transaction so the outcome below can read them; the
            // verification gate itself runs inside, before commit.
            var restoredItems = 0
            // Round 2 Area A P3-15: counters skipped at restore time
            // (locally deleted / owned by another user) count as
            // skipped in the outcome, like codec-dropped entries.
            var restoreSkippedCounters = 0
            // Round 11 Area A P3-2: counters skipped only
            // because restoring them would pass the cap.
            var capSkippedCounters = 0
            var activeCounterCountAfterRestore = 0
            val restoredCounterIds = mutableSetOf<String>()
            var staleReductionsKept = 0
            val expectedDayCounts = mutableMapOf<String, Long>()
            val expectedCounters = mutableMapOf<String, Triple<String, Long, Long>>()
            localDb.withTransaction {
            // Round 8 Area A P2 (restore profile read): the
            // existing profile (and earliest local day) were
            // read BEFORE the transaction and the merged
            // profile computed from that snapshot — a local
            // profile edit landing between the read and the
            // upsert was silently overwritten by the stale
            // merge. Read + judge + merge now run inside the
            // same transaction as the writes they feed.
            val existingProfile = profileDao.getProfile(userId)
            val now = System.currentTimeMillis()
            val backupStarted = payload.startedAtMillis?.takeIf { it > 0L }
            val localStarted = existingProfile?.startedAtMillis?.takeIf { it > 0L }
            val earliestBackupDayMillis = payload.days.minOfOrNull { it.first }?.let { key ->
                try {
                    LocalDate.parse(key)
                        .atStartOfDay(java.time.ZoneId.systemDefault())
                        .toInstant()
                        .toEpochMilli()
                } catch (_: Exception) {
                    null
                }
            }
            val earliestLocalDayMillis = getEarliestLocalDayMillis(userId)
            val resolvedStartedAt = listOfNotNull(
                backupStarted,
                localStarted,
                earliestBackupDayMillis?.takeIf { it > 0L },
                earliestLocalDayMillis?.takeIf { it > 0L }
            ).minOrNull() ?: now
            // Round 6 Area A P2: stale-backup guard. Backup profile
            // fields used to overwrite the local profile wholesale,
            // so restoring an old backup reverted a newer name /
            // plan / reminders. A field applies only when the
            // backup's stamp for it (field stamp, else export time)
            // is at least the local field stamp; with no time
            // evidence on an already-setup profile, local wins.
            // A fresh / not-setup profile takes the backup as
            // before. Kept-back fields raise the outcome warning.
            fun backupFieldApplies(
                backupStamp: Long,
                localStamp: Long,
                valuesEqual: Boolean = false
            ): Boolean {
                if (existingProfile == null || !existingProfile.setupCompleted) {
                    return true
                }
                // Round 7 Area A P2 (profile compare): an equal
                // value is not a stale overwrite — applying it
                // changes nothing and must not raise the stale
                // warning. And a legacy local row with no field
                // stamp still carries its row updatedAt as
                // evidence; comparing against 0 let any stale
                // backup revert its fields.
                if (valuesEqual) return true
                val localEvidence = localStamp.takeIf { it > 0L }
                    ?: existingProfile.updatedAtMillis
                val evidence = backupStamp.takeIf { it > 0L }
                    ?: payload.exportedAtMillis.takeIf { it > 0L }
                if (evidence == null) {
                    staleBackupKeptLocal = true
                    return false
                }
                if (evidence < localEvidence) {
                    staleBackupKeptLocal = true
                    return false
                }
                return true
            }
            val applyName = payload.displayName != null && backupFieldApplies(
                payload.displayNameUpdatedAtMillis,
                existingProfile?.displayNameUpdatedAtMillis ?: 0L,
                valuesEqual = payload.displayName == existingProfile?.displayName
            )
            val applyTarget = payload.dailyTarget != null && backupFieldApplies(
                payload.dailyTargetUpdatedAtMillis,
                existingProfile?.dailyTargetUpdatedAtMillis ?: 0L,
                valuesEqual = payload.dailyTarget == existingProfile?.dailyTarget
            )
            val applyReminders = (payload.reminder1Hour != null ||
                payload.reminder1Minute != null ||
                payload.reminder2Hour != null ||
                payload.reminder2Minute != null ||
                payload.remindersEnabled != null) && backupFieldApplies(
                payload.remindersUpdatedAtMillis,
                existingProfile?.remindersUpdatedAtMillis ?: 0L,
                valuesEqual = existingProfile != null &&
                    (payload.reminder1Hour ?: existingProfile.reminder1Hour) ==
                        existingProfile.reminder1Hour &&
                    (payload.reminder1Minute ?: existingProfile.reminder1Minute) ==
                        existingProfile.reminder1Minute &&
                    (payload.reminder2Hour ?: existingProfile.reminder2Hour) ==
                        existingProfile.reminder2Hour &&
                    (payload.reminder2Minute ?: existingProfile.reminder2Minute) ==
                        existingProfile.reminder2Minute &&
                    (payload.remindersEnabled ?: existingProfile.remindersEnabled) ==
                        existingProfile.remindersEnabled
            )
            val applyTheme = payload.themeMode != null && backupFieldApplies(
                payload.themeUpdatedAtMillis,
                existingProfile?.themeUpdatedAtMillis ?: 0L,
                valuesEqual = payload.themeMode?.let {
                    com.example.ui.theme.AppThemeMode.fromStorageKey(it).storageKey
                } == existingProfile?.themeMode
            )
            // Round 7 Area A P2: never fabricate a stamp from
            // exportedAt (the field existed then; it was not
            // edited then). An applied field keeps the later
            // real stamp; with no real stamp on either side of
            // an already-setup profile, the deliberate restore
            // itself is the edit event (now), so the restored
            // value actually uploads instead of losing the next
            // merge to absent evidence.
            fun mergedStamp(backupStamp: Long, localStamp: Long, applied: Boolean): Long =
                when {
                    !applied -> localStamp
                    backupStamp > 0L || localStamp > 0L ->
                        maxOf(backupStamp, localStamp)
                    existingProfile?.setupCompleted == true -> now
                    else -> 0L
                }
            val mergedProfile = (existingProfile ?: UserProfileEntity(
                userId = userId,
                displayName = payload.displayName ?: "Friend"
            )).copy(
                displayName = if (applyName) {
                    payload.displayName ?: existingProfile?.displayName ?: "Friend"
                } else {
                    existingProfile?.displayName ?: payload.displayName ?: "Friend"
                },
                dailyTarget = if (applyTarget) {
                    payload.dailyTarget ?: existingProfile?.dailyTarget
                        ?: DEFAULT_DAILY_TARGET
                } else {
                    existingProfile?.dailyTarget ?: payload.dailyTarget
                        ?: DEFAULT_DAILY_TARGET
                },
                // Round 4 Area A P3 + Round 5 P3: setup completes
                // only when the backup carries PERSONAL profile/data
                // (groups alone do not count) or was already
                // complete locally.
                setupCompleted = hasPersonalContent ||
                    (existingProfile?.setupCompleted == true),
                reminder1Hour = if (applyReminders) {
                    payload.reminder1Hour ?: existingProfile?.reminder1Hour ?: 18
                } else {
                    existingProfile?.reminder1Hour ?: payload.reminder1Hour ?: 18
                },
                reminder1Minute = if (applyReminders) {
                    payload.reminder1Minute ?: existingProfile?.reminder1Minute ?: 0
                } else {
                    existingProfile?.reminder1Minute ?: payload.reminder1Minute ?: 0
                },
                reminder2Hour = if (applyReminders) {
                    payload.reminder2Hour ?: existingProfile?.reminder2Hour ?: 21
                } else {
                    existingProfile?.reminder2Hour ?: payload.reminder2Hour ?: 21
                },
                reminder2Minute = if (applyReminders) {
                    payload.reminder2Minute ?: existingProfile?.reminder2Minute ?: 0
                } else {
                    existingProfile?.reminder2Minute ?: payload.reminder2Minute ?: 0
                },
                remindersEnabled = if (applyReminders) {
                    payload.remindersEnabled ?: existingProfile?.remindersEnabled ?: true
                } else {
                    existingProfile?.remindersEnabled ?: payload.remindersEnabled ?: true
                },
                startedAtMillis = resolvedStartedAt,
                pendingSync = true,
                // Round 4 Area A P2: preserve the BACKUP's time for
                // restored metadata, not restore-time "now" — stamping
                // now made stale backup metadata beat newer edits from
                // another device in every timestamp merge. Falls back
                // to the local row's time, then now only when neither
                // side carries any timestamp evidence.
                updatedAtMillis = listOfNotNull(
                    payload.exportedAtMillis.takeIf { it > 0L },
                    existingProfile?.updatedAtMillis?.takeIf { it > 0L }
                ).maxOrNull() ?: now,
                themeMode = if (applyTheme) {
                    payload.themeMode?.let {
                        com.example.ui.theme.AppThemeMode.fromStorageKey(it).storageKey
                    } ?: existingProfile?.themeMode
                        ?: com.example.ui.theme.AppThemeMode.BLACK_AND_WHITE.storageKey
                } else {
                    existingProfile?.themeMode ?: payload.themeMode?.let {
                        com.example.ui.theme.AppThemeMode.fromStorageKey(it).storageKey
                    } ?: com.example.ui.theme.AppThemeMode.BLACK_AND_WHITE.storageKey
                },
                displayNameUpdatedAtMillis = mergedStamp(
                    payload.displayNameUpdatedAtMillis,
                    existingProfile?.displayNameUpdatedAtMillis ?: 0L, applyName
                ),
                dailyTargetUpdatedAtMillis = mergedStamp(
                    payload.dailyTargetUpdatedAtMillis,
                    existingProfile?.dailyTargetUpdatedAtMillis ?: 0L, applyTarget
                ),
                remindersUpdatedAtMillis = mergedStamp(
                    payload.remindersUpdatedAtMillis,
                    existingProfile?.remindersUpdatedAtMillis ?: 0L, applyReminders
                ),
                themeUpdatedAtMillis = mergedStamp(
                    payload.themeUpdatedAtMillis,
                    existingProfile?.themeUpdatedAtMillis ?: 0L, applyTheme
                )
            )
            profileDao.upsertProfile(mergedProfile)
            for ((dateKey, backupCount) in payload.days) {
                val localExisting = dailyDao.getDay(userId, dateKey)
                val backupUpdatedAtMillis = payload.dayUpdatedAtMillis[dateKey]?.takeIf { it > 0L }
                // Round 6 Area A P2: reduction guard — a local
                // manual reduction newer than the backup's
                // evidence (day stamp, else export time) is kept;
                // with NO backup time evidence the reduction is
                // kept too (the old code required a day stamp, so
                // a stamp-less stale backup resurrected the
                // corrected-away count via maxOf).
                val backupEvidenceMillis = backupUpdatedAtMillis
                    ?: payload.exportedAtMillis.takeIf { it > 0L }
                val keepNewerManualEdit =
                    localExisting != null &&
                        localExisting.isManualEdit &&
                        (backupEvidenceMillis == null ||
                            localExisting.updatedAtMillis > backupEvidenceMillis)
                if (keepNewerManualEdit && localExisting != null &&
                    backupCount > localExisting.count
                ) {
                    staleReductionsKept++
                }
                if (keepNewerManualEdit && localExisting != null) {
                    dailyDao.upsertDay(
                        localExisting.copy(
                            pendingSync = true
                        )
                    )
                    expectedDayCounts[dateKey] = localExisting.count
                } else {
                    val mergedCount = maxOf(localExisting?.count ?: 0L, backupCount)
                    // R4-C9: restore the day's own target from the backup when present,
                    // else keep the local row's target, else the profile target.
                    // Round 5 Area A P3: fall back to the BACKUP
                    // profile's target before the local/default —
                    // a backup carrying dailyTarget=3100 but days
                    // without their own target restored those days
                    // judged by 2600 on a fresh phone.
                    // Round 7 Area A P2 (stale backup day
                    // target): the backup's day target applies
                    // only when it is not older than the local
                    // row (and never over a metadata-pending
                    // local target); the profile-target fallback
                    // likewise uses the backup profile target
                    // only when that field actually applied —
                    // a stale backup re-judged restored days by
                    // its old target.
                    val backupDayTarget = payload.dayDailyTargets[dateKey]
                        ?.takeIf { it > 0 }
                    val localDayTarget = localExisting?.dailyTarget
                        ?.takeIf { it > 0 }
                    val backupTargetStale = localExisting != null &&
                        localDayTarget != null && backupDayTarget != null &&
                        backupDayTarget != localDayTarget &&
                        (localExisting.metadataPendingSync ||
                            backupEvidenceMillis == null ||
                            localExisting.updatedAtMillis > backupEvidenceMillis)
                    if (backupTargetStale) staleBackupKeptLocal = true
                    val restoredTarget = when {
                        backupTargetStale -> localDayTarget ?: DEFAULT_DAILY_TARGET
                        backupDayTarget != null -> backupDayTarget
                        localDayTarget != null -> localDayTarget
                        applyTarget -> payload.dailyTarget?.takeIf { it > 0 }
                            ?: existingProfile?.dailyTarget?.takeIf { it > 0 }
                            ?: DEFAULT_DAILY_TARGET
                        else -> existingProfile?.dailyTarget?.takeIf { it > 0 }
                            ?: payload.dailyTarget?.takeIf { it > 0 }
                            ?: DEFAULT_DAILY_TARGET
                    }
                    dailyDao.upsertDay(
                        DailyCountEntity(
                            userId = userId,
                            dateKey = dateKey,
                            count = mergedCount,
                            pendingSync = true,
                            // Round 2 Area A P1-3: preserve the existing
                            // row's manual flag. Round 3 Area A P1-2:
                            // the baseline comes from
                            // restoreBaseline() — preserving a stale
                            // local baseline under a backup count that
                            // is already in the cloud re-pushed the
                            // difference as a fresh delta (double).
                            isManualEdit = localExisting?.isManualEdit ?: false,
                            // Round 4 Area A P2: the row's own time
                            // (backup edit time / local edit time /
                            // export time), never restore-time now —
                            // see the profile stamp above.
                            updatedAtMillis = listOfNotNull(
                                backupUpdatedAtMillis,
                                localExisting?.updatedAtMillis?.takeIf { it > 0L },
                                payload.exportedAtMillis.takeIf { it > 0L }
                            ).maxOrNull() ?: now,
                            dailyTarget = restoredTarget,
                            lastSyncedCount = restoreBaseline(
                                localCount = localExisting?.count ?: 0L,
                                localBaseline = localExisting?.lastSyncedCount ?: -1L,
                                localIsManualEdit = localExisting?.isManualEdit ?: false,
                                backupCount = backupCount,
                                backupBaseline = payload.dayLastSyncedCounts[dateKey] ?: -1L,
                                backupUpdatedAtMillis = backupUpdatedAtMillis ?: 0L,
                                exportedAtMillis = payload.exportedAtMillis
                            ),
                            metadataPendingSync =
                                (localExisting?.metadataPendingSync ?: false) ||
                                    restoredTarget != (localExisting?.dailyTarget ?: 0)
                        )
                    )
                    expectedDayCounts[dateKey] = mergedCount
                }
                restoredItems++
            }
            // Round 11 Area A P3-2: restore must respect the
            // same cap as creation — 600 local + 600 new backup
            // counters used to land at 1,200 active and backup
            // export then hard-failed. New ids past the cap are
            // skipped and reported; updates to existing rows
            // never increase the count and always apply.
            var activeCounterCount = customDao.countActiveCounters(userId)
            for (counter in payload.customCounters) {
                val localExisting = customDao.getCounter(counter.id)
                if (localExisting?.isDeleted == true) {
                    restoreSkippedCounters++
                    continue
                }
                // Round 2 Area A P3-15: never steal another user's
                // counter row by restoring a backup carrying its id —
                // the upsert re-owned it to the restoring user.
                if (localExisting != null && localExisting.userId != userId) {
                    restoreSkippedCounters++
                    continue
                }
                val isNewActiveCounter = localExisting == null &&
                    counter.id !in restoredCounterIds
                if (isNewActiveCounter &&
                    activeCounterCount >= MAX_CUSTOM_COUNTERS
                ) {
                    capSkippedCounters++
                    restoreSkippedCounters++
                    continue
                }
                // Round 6 Area A P2: same reduction guard as
                // days, and a NEWER backup's name/target applies
                // (local meta used to win unconditionally, so a
                // rename in a newer backup never restored).
                val counterEvidenceMillis = counter.updatedAtMillis.takeIf { it > 0L }
                    ?: payload.exportedAtMillis.takeIf { it > 0L }
                val keepCounterReduction = localExisting != null &&
                    localExisting.isManualEdit &&
                    (counterEvidenceMillis == null ||
                        localExisting.updatedAtMillis > counterEvidenceMillis)
                if (keepCounterReduction && localExisting != null &&
                    counter.currentCount > localExisting.currentCount
                ) {
                    staleReductionsKept++
                }
                val mergedCount = if (keepCounterReduction && localExisting != null) {
                    localExisting.currentCount
                } else {
                    maxOf(localExisting?.currentCount ?: 0L, counter.currentCount)
                }
                // Round 7 Area A P2: a metadata-pending local
                // rename/target is un-uploaded local intent —
                // backup meta never overwrites it; a stale
                // backup meta kept back raises the warning
                // instead of silently keeping either side.
                val applyCounterMeta = localExisting == null ||
                    (!localExisting.metadataPendingSync &&
                        counterEvidenceMillis != null &&
                        counterEvidenceMillis >= localExisting.updatedAtMillis)
                if (!applyCounterMeta && localExisting != null &&
                    (counter.name != localExisting.name ||
                        counter.targetCount != localExisting.targetCount)
                ) {
                    staleBackupKeptLocal = true
                }
                val resolvedCounterName = if (applyCounterMeta) {
                    counter.name
                } else {
                    localExisting?.name ?: counter.name
                }
                val resolvedCounterTarget = if (applyCounterMeta) {
                    counter.targetCount
                } else {
                    localExisting?.targetCount ?: counter.targetCount
                }
                customDao.upsertCounter(
                    CustomCounterEntity(
                        id = counter.id,
                        userId = userId,
                        name = resolvedCounterName,
                        targetCount = resolvedCounterTarget,
                        currentCount = mergedCount,
                        pendingSync = true,
                        // Round 2 Area A P1-3 + Round 3 Area A P1-2:
                        // same manual preservation + restoreBaseline
                        // as restored days above.
                        isManualEdit = localExisting?.isManualEdit ?: false,
                        isDeleted = false,
                        // Round 10 Area A P2-2 + Round 11 Area A
                        // P2-1: an explicitly restored counter is
                        // a re-creation — fresh createdAt plus the
                        // separate recreated marker (written after
                        // the transaction) block every
                        // deleted-elsewhere purge. The baseline is
                        // NOT -1 any more: -1 made the resolver
                        // treat the cloud count as the baseline,
                        // so this device's unsynced taps (merged
                        // count past the restore baseline) were
                        // eaten whenever another device had pushed
                        // the cloud total past the local count.
                        // restoreBaseline preserves exactly the
                        // unsynced delta, so the sync total is
                        // cloud + local delta + other-device delta.
                        createdAtMillis = now,
                        // Round 4 Area A P2: backup/local row time,
                        // not restore-time now (see profile stamp).
                        updatedAtMillis = listOfNotNull(
                            counter.updatedAtMillis.takeIf { it > 0L },
                            localExisting?.updatedAtMillis?.takeIf { it > 0L },
                            payload.exportedAtMillis.takeIf { it > 0L }
                        ).maxOrNull() ?: now,
                        // A kept manual reduction keeps its own
                        // baseline too — the backup's baseline
                        // can sit above the reduced count.
                        lastSyncedCount = if (keepCounterReduction &&
                            localExisting != null
                        ) {
                            localExisting.lastSyncedCount
                        } else restoreBaseline(
                            localCount = localExisting?.currentCount ?: 0L,
                            localBaseline = localExisting?.lastSyncedCount ?: -1L,
                            localIsManualEdit = localExisting?.isManualEdit ?: false,
                            backupCount = counter.currentCount,
                            backupBaseline = counter.lastSyncedCount,
                            backupUpdatedAtMillis = counter.updatedAtMillis,
                            exportedAtMillis = payload.exportedAtMillis
                        ),
                        // Round 7 Area A P2 (fresh counter
                        // metadata): a counter with no local row
                        // is metadata-pending — its name/target
                        // have never uploaded from this phone,
                        // and with the flag clear a cloud copy
                        // under the same id won the merge and
                        // the restored rename/target was lost.
                        metadataPendingSync =
                            localExisting == null ||
                                localExisting.metadataPendingSync ||
                                resolvedCounterName != localExisting.name ||
                                resolvedCounterTarget != localExisting.targetCount
                    )
                )
                expectedCounters[counter.id] = Triple(
                    resolvedCounterName, resolvedCounterTarget, mergedCount
                )
                if (isNewActiveCounter) activeCounterCount++
                restoredCounterIds.add(counter.id)
                restoredItems++
            }
            activeCounterCountAfterRestore = activeCounterCount
            // Round 7 Area A P2 (profile compare): verify
            // INSIDE the transaction, comparing the whole
            // merged profile and every restored counter — the
            // old post-commit gate checked only startedAt +
            // day counts, so a profile/counter mismatch
            // reported success, and a gate failure after commit
            // left the half-verified restore in place while
            // reporting failure. Throwing here rolls back.
            val verifiedProfile = profileDao.getProfile(userId)
                ?: throw IllegalStateException(
                    "Restore verification failed: profile missing after restore."
                )
            if (verifiedProfile != mergedProfile) {
                throw IllegalStateException(
                    "Restore verification failed: profile was not preserved."
                )
            }
            for ((dateKey, expectedCount) in expectedDayCounts) {
                val savedDay = dailyDao.getDay(userId, dateKey)
                if (savedDay == null || savedDay.count < expectedCount) {
                    throw IllegalStateException(
                        "Restore verification failed for $dateKey."
                    )
                }
            }
            for ((counterId, expected) in expectedCounters) {
                val saved = customDao.getCounter(counterId)
                if (saved == null || saved.name != expected.first ||
                    saved.targetCount != expected.second ||
                    saved.currentCount < expected.third
                ) {
                    throw IllegalStateException(
                        "Restore verification failed for counter $counterId."
                    )
                }
            }
            } // withTransaction

            // Round 11 Area A P2-1: mark re-created counters
            // only after the restore committed.
            markRecreatedCounters(userId, restoredCounterIds)
            val restoreWarnings = buildList {
                if (capSkippedCounters > 0) {
                    add(
                        "$capSkippedCounters counter(s) were not restored — " +
                            "the limit is $MAX_CUSTOM_COUNTERS custom counters. " +
                            "Delete a counter and restore again to bring them back."
                    )
                } else if (activeCounterCountAfterRestore > MAX_CUSTOM_COUNTERS) {
                    add(
                        "You have $activeCounterCountAfterRestore custom counters, " +
                            "over the $MAX_CUSTOM_COUNTERS limit — delete " +
                            "${activeCounterCountAfterRestore - MAX_CUSTOM_COUNTERS} " +
                            "so backup export works."
                    )
                }
                when {
                    staleBackupKeptLocal && staleReductionsKept > 0 ->
                        add("This backup was older than your current data — newer name/plan/reminders and $staleReductionsKept corrected count(s) were kept.")
                    staleBackupKeptLocal ->
                        add("This backup was older than your current profile — your newer name/plan/reminders were kept.")
                    staleReductionsKept > 0 ->
                        add("This backup was older than $staleReductionsKept corrected count(s) — your corrections were kept.")
                }
            }
            Result.success(
                RestoreOutcome(
                    restoredItems = restoredItems,
                    skippedEntries = payload.droppedDays + payload.droppedCounters + payload.droppedProfileFields + payload.droppedGroups + payload.droppedLedgerDays + restoreSkippedCounters,
                    groupsJson = payload.groups,
                    groupDailyLedger = payload.groupDailyLedger,
                    warnings = restoreWarnings
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Round 11 Area A P3-3: rewrite a salvaged malformed doc
     * with canonical field types, preserving the count read
     * inside the transaction (never the stale fetch-time
     * value, so another device's increment cannot be lost).
     * Returns false when the doc vanished or its count can no
     * longer be read exactly — then nothing is overwritten.
     * Round 12 Area A P2-2: EVERY field is re-salvaged from
     * snap.data inside the transaction — only the count was
     * fresh before, so a rename / target / manual-edit stamp
     * landing between the sync fetch and the heal was
     * overwritten with the stale fetch-time values. Stamps
     * and targets are bounded on the way back in, exactly
     * like the pull merge bounds them.
     */
    // Round 13 Area A P3-1: heal returns the FRESH model it
    // wrote (null = not healed). The merge used to resolve
    // against the stale fetch-time salvage, so a change
    // landing between the sync fetch and the heal was
    // merged as if it never happened.
    private suspend fun healMalformedCloudDay(
        uid: String,
        salvaged: FirestoreDailyCount
    ): FirestoreDailyCount? {
        val profileRef = firestore.collection("users").document(uid)
        val docRef = profileRef
            .collection("daily_counts").document(salvaged.dateKey)
        var healedModel: FirestoreDailyCount? = null
        var tombstoned = false
        firestore.runTransaction { tx ->
            healedModel = null
            // Round 15 Area A P2-1: profile tombstone read
            // INSIDE the heal transaction, like every push
            // tx. The day heal ran before the pre-push
            // assertProfileNotTombstoned, and neither heal
            // checked at all — a delete on another device
            // landing mid-sync had its day/counter docs
            // rewritten (resurrected) under the tombstone.
            tombstoned = isTombstoneSnap(tx.get(profileRef))
            if (tombstoned) return@runTransaction null
            val snap = tx.get(docRef)
            if (!snap.exists()) return@runTransaction null
            val fresh = salvageCloudDay(salvaged.dateKey, snap.data)
                ?: return@runTransaction null
            val createdAt = runCatching { snap.getTimestamp("createdAt") }
                .getOrNull()
            // Round 17 Area A P1: preserve delta stamps
            // across the heal rewrite — dropping them would
            // make a landed delta look unlanded on retry.
            // Round 19 Area A P3-2: pass our own key like
            // the push paths — without it a >16-entry map
            // evicted THIS device's stamp on the heal
            // rewrite, and a landing-unknown retry then
            // re-applied its delta.
            val stamps = parseDeltaStamps(
                snap.get("deltaPushIds"), existingDeltaDeviceKey()
            )
            tx.set(
                docRef,
                healedDayFields(uid, fresh) + mapOf<String, Any>(
                    // Round 46 Area A F1: a FUTURE
                    // createdAt is re-stamped too —
                    // preserving it denied the heal
                    // itself whole-doc. A legit past
                    // stamp is preserved exactly.
                    "createdAt" to if (
                        createdAt != null &&
                        !cloudTimestampNeedsRepair(createdAt)
                    ) {
                        createdAt
                    } else {
                        FieldValue.serverTimestamp()
                    },
                    "updatedAt" to FieldValue.serverTimestamp()
                ) + (if (stamps.isEmpty()) {
                    emptyMap()
                } else {
                    mapOf<String, Any>("deltaPushIds" to stamps)
                })
            )
            healedModel = healedDayModel(uid, fresh)
            null
        }.awaitSyncWrite("day heal")
        if (tombstoned) throw deletedAccountException()
        return healedModel
    }

    private suspend fun healMalformedCloudCounter(
        uid: String,
        salvaged: FirestoreCustomCounter
    ): FirestoreCustomCounter? {
        // A locally deleted counter must stay deleted — its
        // cloud doc is being removed, never healed back.
        val localCounter = customDao.getCounter(salvaged.id)
        if (localCounter?.isDeleted == true) return null
        val profileRef = firestore.collection("users").document(uid)
        val docRef = profileRef
            .collection("custom_counters").document(salvaged.id)
        var healedModel: FirestoreCustomCounter? = null
        var tombstoned = false
        firestore.runTransaction { tx ->
            healedModel = null
            // Round 15 Area A P2-1: tombstone inside the tx
            // (see healMalformedCloudDay).
            tombstoned = isTombstoneSnap(tx.get(profileRef))
            if (tombstoned) return@runTransaction null
            val snap = tx.get(docRef)
            if (!snap.exists()) return@runTransaction null
            // P2-2: fresh salvage of every field (see day twin).
            val fresh = salvageCloudCounter(salvaged.id, snap.data)
                ?: return@runTransaction null
            val createdAt = runCatching { snap.getTimestamp("createdAt") }
                .getOrNull()
            // Round 17 Area A P1: preserve delta stamps
            // (see the day heal).
            // Round 19 Area A P3-2: pass our own key like
            // the push paths — without it a >16-entry map
            // evicted THIS device's stamp on the heal
            // rewrite, and a landing-unknown retry then
            // re-applied its delta.
            val stamps = parseDeltaStamps(
                snap.get("deltaPushIds"), existingDeltaDeviceKey()
            )
            tx.set(
                docRef,
                healedCounterFields(
                    uid = uid,
                    fresh = fresh,
                    localName = localCounter?.name,
                    localTargetCount = localCounter?.targetCount
                ) + mapOf<String, Any>(
                    // Round 46 Area A F1: future
                    // createdAt re-stamped (day twin).
                    "createdAt" to if (
                        createdAt != null &&
                        !cloudTimestampNeedsRepair(createdAt)
                    ) {
                        createdAt
                    } else {
                        FieldValue.serverTimestamp()
                    },
                    "updatedAt" to FieldValue.serverTimestamp()
                ) + (if (stamps.isEmpty()) {
                    emptyMap()
                } else {
                    mapOf<String, Any>("deltaPushIds" to stamps)
                })
            )
            // P3-1: fresh model for the merge snapshot.
            healedModel = healedCounterModel(
                uid = uid,
                fresh = fresh,
                localName = localCounter?.name,
                localTargetCount = localCounter?.targetCount
            )
            null
        }.awaitSyncWrite("counter heal")
        if (tombstoned) throw deletedAccountException()
        return healedModel
    }

    /**
     * Synchronizes local Room state with Firestore safely:
     * - Never overwrites local counts with smaller cloud numbers.
     * - Pushes pending local counts, custom counters, & manual edits up to Firestore.
     * - Pulls larger cloud counts down to Room.
     */
    suspend fun syncWithCloud(
        timeoutMs: Long = CLOUD_SYNC_TIMEOUT_MS,
        // Round 17 Area A P3-1: uid-bound sync. Background
        // callers (SyncWorker, widget threshold) capture the
        // account they checked pending work / deletion for;
        // without the binding an account switch landing
        // before performSyncWithCloud read requireUserId()
        // synced the NEW account on the old account's
        // checks (and its deletion guard). Null = legacy
        // foreground callers sync whoever is signed in.
        expectedUserId: String? = null,
        // Quota fix (28 Dec 2026): manual Sync Now passes
        // true so the user can always force a whole-
        // history reconcile; automatic syncs read only
        // the recent window (see syncDailyCountsWithCloud).
        forceFullHistory: Boolean = false
    ): Result<Unit> = withContext(Dispatchers.IO) {
        // S-P2-2 (SM-A2): the mutex used to be held for the whole network sync,
        // so a second caller queued behind it for up to 10s and then timed out
        // — a manual Sync Now looked dead, and the timeout could cancel a
        // nearly-finished sync. Now a caller that finds a sync already running
        // returns at once with a TimeoutException (the in-flight sync covers
        // the same data; the caller's retry path picks up anything left), and
        // the 10s timeout bounds only the work itself, inside the lock.
        // S-P3-1: the whole sync used to run on the caller's dispatcher —
        // triggerSync calls it from viewModelScope (Main), so the merge maths
        // over years of daily rows ran on the UI thread. Room suspend calls
        // and Firestore awaits already suspend off-thread, but the CPU work
        // between them did not. Enforce IO here, at the one public entry
        // point, so every caller (Settings Sync Now, auto-sync, the
        // pre-install sync, the widget bridge) gets it for free.
        if (!syncMutex.tryLock()) {
            return@withContext Result.failure(
                TimeoutException("Sync already in progress — an earlier sync is still running")
            )
        }
        // Round 15 Area A P2-2: the timeout used to CANCEL
        // performSyncWithCloud and release syncMutex while
        // its Firestore writes could still land afterwards
        // (cancelling a Task await does not cancel the
        // write). Delete/restore/export then took the mutex
        // and ran against a sync whose writes landed mid-
        // wipe / mid-restore, resurrecting data. Now the
        // sync runs detached under a supervisor — neither
        // the timeout nor caller cancellation cancels it —
        // and the mutex is released only after the work
        // has actually completed (every write acked). The
        // caller still gets its timeout result on time; a
        // background waiter owns the unlock, so delete /
        // restore / export (withLock) wait for the real
        // completion instead of racing late writes.
        val syncScope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + Dispatchers.IO
        )
        val syncJob = syncScope.async {
            performSyncWithCloud(expectedUserId, forceFullHistory)
        }
        var unlockHandedOff = false
        fun handOffUnlock() {
            if (unlockHandedOff) return
            unlockHandedOff = true
            syncScope.launch {
                try {
                    syncJob.await()
                } catch (_: Exception) {
                    // Result already reported as timeout /
                    // cancellation to the caller; completion
                    // is all the unlock waits for.
                }
                // Round 16 Area A P1-2: a write that timed
                // out landing-unknown registered on the
                // barrier before performSync returned —
                // the mutex releases only after it settles.
                try {
                    currentSyncLandingBarrier()?.join()
                } finally {
                    syncMutex.unlock()
                }
            }
        }
        try {
            withTimeoutOrNull(timeoutMs) {
                syncJob.await()
            } ?: run {
                handOffUnlock()
                Result.failure(
                    TimeoutException(
                        "syncWithCloud timed out after ${timeoutMs}ms"
                    )
                )
            }
        } catch (e: CancellationException) {
            if (!syncJob.isCompleted) handOffUnlock()
            throw e
        } finally {
            // Round 16 Area A P1-2: even a sync that
            // returned inside the caller timeout may have
            // left a landing-unknown write on the barrier
            // — hand the unlock off instead of releasing
            // the mutex over a write that may still land.
            val barrier = currentSyncLandingBarrier()
            if (!unlockHandedOff &&
                barrier != null && !barrier.isCompleted
            ) {
                handOffUnlock()
            }
            if (!unlockHandedOff) syncMutex.unlock()
        }
    }

    private suspend fun performSyncWithCloud(
        expectedUserId: String? = null,
        forceFullHistory: Boolean = false
    ): Result<Unit> {
        // Round 2 Area A P1-2: anything created at/after this instant
        // was not in the cloud snapshots this sync fetches, so its
        // absence from them proves nothing — the deleted-elsewhere
        // purge below must never hard-delete it.
        val syncStartedAtMillis = System.currentTimeMillis()
        val uid = try {
            requireUserId()
        } catch (e: Exception) {
            return Result.failure(e)
        }
        // Round 17 Area A P3-1: bound sync refuses a
        // different signed-in account (see syncWithCloud).
        if (!expectedUserId.isNullOrBlank() &&
            uid != expectedUserId.trim()
        ) {
            return Result.failure(
                IllegalStateException(
                    SYNC_ACCOUNT_CHANGED_MESSAGE
                )
            )
        }
        // Round 6 Area A P1: no sync during account deletion,
        // whichever entry point started it.
        try {
            checkNotDeleting(uid)
        } catch (e: Exception) {
            return Result.failure(e)
        }

        val profileRef = firestore.collection("users").document(uid)
        val countsCollection = profileRef.collection("daily_counts")
        val customCollection = profileRef.collection("custom_counters")
        // Round 11 Area A P3-2/P3-3: partial-sync warnings (malformed /
        // over-cap records skipped, surfaced at the end).
        val syncWarnings = mutableListOf<String>()

        return try {
            // 1. Sync user profile, 2-5. daily counts and
            // 6. custom counters run in extracted helpers
            // (syncProfileWithCloud / syncDailyCountsWithCloud /
            // syncCustomCountersWithCloud below) — this method
            // exceeded the JVM 64KB method limit whole. Order,
            // warnings list and early-return semantics are
            // unchanged: a Failed profile outcome returns its
            // Result here, before any day/counter push runs.
            val profileOutcome = when (
                val outcome = syncProfileWithCloud(
                    uid, profileRef, syncWarnings
                )
            ) {
                is ProfileSyncOutcome.Failed -> return outcome.result
                is ProfileSyncOutcome.Completed -> outcome
            }
            var profilePushDenied = profileOutcome.profilePushDenied
            val profileSnapshotBeforePush =
                profileOutcome.profileSnapshotBeforePush
            val cloudProfileSnap = profileOutcome.cloudProfileSnap
            var cloudProfileConfirmed =
                profileOutcome.cloudProfileConfirmed
            val cloudProfile = profileOutcome.cloudProfile
            val cloudStartedMillis = profileOutcome.cloudStartedMillis
            val cloudDocHasSetup = profileOutcome.cloudDocHasSetup

            val cloudByDate = syncDailyCountsWithCloud(
                uid, countsCollection, syncWarnings, forceFullHistory
            )

            val cloudCustomById = syncCustomCountersWithCloud(
                uid, customCollection, syncStartedAtMillis, syncWarnings
            )

            // If existing counts or custom counters were found in Firestore (or locally), ensure setupCompleted is true
            val hasAnyCountsOrCounters = cloudByDate.isNotEmpty() ||
                cloudCustomById.isNotEmpty() ||
                dailyDao.hasAnyDay(uid) ||
                customDao.hasAnyActiveCounter(uid)
            val profileAfterCounts = profileDao.getProfile(uid)
            if (hasAnyCountsOrCounters && (profileAfterCounts == null || !profileAfterCounts.setupCompleted)) {
                val fallbackName = profileAfterCounts?.displayName?.takeIf { it.isNotBlank() }
                    ?: cloudProfile?.displayName?.takeIf { it.isNotBlank() }
                    ?: auth.currentUser?.displayName?.takeIf { it.isNotBlank() }
                    ?: "Friend"
                ensureExistingAccountSetupCompleted(
                    userId = uid,
                    fallbackName = fallbackName,
                    accountCreatedAtMillis = cloudStartedMillis.takeIf { it > 0L }
                        ?: (auth.currentUser?.metadata?.creationTimestamp ?: 0L)
                )
                val healedLocal = profileDao.getProfile(uid)
                // Fix 112 (Round 6 S6-P1-1): same guard as step 1 — a
                // previously-synced account must never recreate its deleted
                // cloud profile from the heal path either. (A synced account
                // always has setupCompleted true locally, so in practice this
                // only ever skips the create/update for a stale device.)
                if (healedLocal != null && healedLocal.lastSyncedAtMillis <= 0L) {
                    if (cloudProfileSnap != null && !cloudProfileSnap.exists()) {
                        val createPayload = mapOf(
                            "userId" to uid,
                            "displayName" to cleanProfileName(healedLocal.displayName),
                            "startedAtMillis" to healedLocal.startedAtMillis.coerceAtLeast(0L),
                            "dailyTarget" to healedLocal.dailyTarget.coerceIn(1, ONE_CRORE.toInt()).toLong(),
                            "setupCompleted" to true,
                            "reminder1Hour" to healedLocal.reminder1Hour.coerceIn(0, 23).toLong(),
                            "reminder1Minute" to healedLocal.reminder1Minute.coerceIn(0, 59).toLong(),
                            "reminder2Hour" to healedLocal.reminder2Hour.coerceIn(0, 23).toLong(),
                            "reminder2Minute" to healedLocal.reminder2Minute.coerceIn(0, 59).toLong(),
                            "remindersEnabled" to healedLocal.remindersEnabled,
                            "displayNameUpdatedAtMillis" to healedLocal.displayNameUpdatedAtMillis.coerceAtLeast(0L),
                            "dailyTargetUpdatedAtMillis" to healedLocal.dailyTargetUpdatedAtMillis.coerceAtLeast(0L),
                            "remindersUpdatedAtMillis" to healedLocal.remindersUpdatedAtMillis.coerceAtLeast(0L),
                            "themeUpdatedAtMillis" to healedLocal.themeUpdatedAtMillis.coerceAtLeast(0L),
                            "createdAt" to FieldValue.serverTimestamp(),
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                        try {
                            createProfileGuarded(uid, createPayload)
                            cloudProfileConfirmed = true
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            // Round 15 Area A P2-3: NOT best-
                            // effort. Swallowing this failure
                            // let the end-of-sync stamp set
                            // lastSyncedAtMillis on an account
                            // whose cloud profile was never
                            // created — the next sync then
                            // misread the missing profile as
                            // deleted-on-another-device
                            // (Fix 112) and refused forever.
                            // Round 45 F1: a rules denial
                            // isolates below, but
                            // cloudProfileConfirmed stays
                            // false, so nothing is stamped
                            // and the retry creates it.
                            if (e.message?.contains(
                                    ACCOUNT_DELETED_ON_ANOTHER_DEVICE_MESSAGE
                                ) != true
                            ) {
                                handleFirestoreError(
                                    e, OperationType.CREATE,
                                    profileRef.path, auth
                                )
                            }
                            // Round 45 Area A F1: a rules-denied
                            // profile push isolates with an honest
                            // warning — days/counters still sync,
                            // the profile stays pending. Tombstone
                            // and transient failures still abort.
                            if (e.message?.contains(
                                    ACCOUNT_DELETED_ON_ANOTHER_DEVICE_MESSAGE
                                ) == true ||
                                !isIsolatablePushFailure(e)
                            ) throw e
                            profilePushDenied = true
                            syncWarnings.add(
                                "Your profile could not be uploaded " +
                                    "— the server refused it, so it " +
                                    "stays pending on this phone. " +
                                    "Your counts still synced. " +
                                    "Please contact support if " +
                                    "this keeps happening."
                            )
                        }
                    } else if (cloudProfileSnap != null && (!cloudDocHasSetup || cloudProfile?.setupCompleted != true)) {
                        // Round 14 Area A P2-1: same fresh-tx
                        // salvage merge as step 1 — this path
                        // also pushed the healed local row
                        // whole over salvageable cloud fields.
                        try {
                            val healed = healMalformedProfileGuarded(
                                uid, healedLocal
                            )
                            profileDao.upsertProfileIfUnchanged(
                                expected = healedLocal,
                                entity = healed.copy(
                                    pendingSync = false
                                )
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            // Round 15 Area A P2-3: like the
                            // create twin above — a
                            // swallowed heal failure was
                            // stamped as synced, and the
                            // still-broken cloud profile was
                            // never retried as a heal.
                            // Round 45 F1 isolation keeps
                            // profilePushDenied set, so the
                            // end-of-sync mark cannot clear
                            // pending over the failure.
                            if (e.message?.contains(
                                    ACCOUNT_DELETED_ON_ANOTHER_DEVICE_MESSAGE
                                ) != true
                            ) {
                                handleFirestoreError(
                                    e, OperationType.UPDATE,
                                    profileRef.path, auth
                                )
                            }
                            // Round 45 Area A F1: a rules-denied
                            // profile push isolates with an honest
                            // warning — days/counters still sync,
                            // the profile stays pending. Tombstone
                            // and transient failures still abort.
                            if (e.message?.contains(
                                    ACCOUNT_DELETED_ON_ANOTHER_DEVICE_MESSAGE
                                ) == true ||
                                !isIsolatablePushFailure(e)
                            ) throw e
                            profilePushDenied = true
                            syncWarnings.add(
                                "Your profile could not be uploaded " +
                                    "— the server refused it, so it " +
                                    "stays pending on this phone. " +
                                    "Your counts still synced. " +
                                    "Please contact support if " +
                                    "this keeps happening."
                            )
                        }
                    }
                }
            } else if (profileAfterCounts != null && profileAfterCounts.setupCompleted) {
                val earliestDayMillis = getEarliestLocalDayMillis(uid)
                val earliestStart = listOfNotNull(
                    profileAfterCounts.startedAtMillis.takeIf { it > 0L },
                    cloudStartedMillis.takeIf { it > 0L },
                    earliestDayMillis?.takeIf { it > 0L }
                ).minOrNull()
                if (earliestStart != null && (profileAfterCounts.startedAtMillis <= 0L || earliestStart < profileAfterCounts.startedAtMillis)) {
                    // Round 5 Area A P2: atomic field update.
                    profileDao.updateStartedAtIfEarlier(uid, earliestStart)
                }
            }

            val syncedAt = System.currentTimeMillis()
            val currentProfile = profileDao.getProfile(uid)
            // Round 15 Area A P2-3: never stamp a first-ever
            // lastSynced without a confirmed cloud profile
            // (see cloudProfileConfirmed) — the stamp would
            // make a later missing-profile read look like a
            // deletion on another device.
            if (currentProfile != null &&
                (currentProfile.lastSyncedAtMillis > 0L ||
                    cloudProfileConfirmed)
            ) {
                // Fix 124 (Round 8 S-P2-3) + Fix 120 (Round 7 S-P2-4):
                // only clear pendingSync when the profile is unchanged
                // since BEFORE the push step — i.e. no edit landed while
                // the push was in flight. A mid-sync edit keeps pendingSync
                // set (the next sync uploads the new values); the sync
                // timestamp still advances either way.
                // Round 4 Area A P1/P2: full-row compare-and-mark in
                // one transaction — the old updatedAt+pending check
                // (then an unconditional mark) cleared a
                // same-millisecond edit that landed mid-push.
                val snapshot = profileSnapshotBeforePush
                // Round 45 Area A F1: a denied profile
                // push never clears pending, even when
                // the row is unchanged since the push.
                val marked = !profilePushDenied &&
                    snapshot != null && currentProfile == snapshot &&
                    profileDao.markProfileSyncedIfUnchanged(snapshot, syncedAt)
                if (!marked) {
                    profileDao.stampLastSyncedAt(uid, syncedAt)
                }
            }

            // Round 11 Area A P3-2/P3-3: publish (or clear)
            // the partial-sync warning with the result.
            // Round 38 Area A F2: joined via
            // joinWarningsCapped — up to seven warnings
            // (~990 chars) were capped whole at 500 on
            // persist/read/banner, silently dropping the
            // later warnings mid-sentence. Whole warnings
            // that fit are kept, the rest summarized as
            // "+N more warning(s)".
            setSyncWarning(
                uid,
                joinWarningsCapped(syncWarnings)
            )
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // Extracted from performSyncWithCloud (JVM 64KB method
    // limit): step 1, profile sync. The two deleted-elsewhere
    // early returns come back as Failed carrying the exact
    // Result the inline code returned; the caller returns it
    // before the day/counter phases, as before. Everything
    // the later phases read is in Completed.
    private sealed interface ProfileSyncOutcome {
        data class Completed(
            val profilePushDenied: Boolean,
            val profileSnapshotBeforePush: UserProfileEntity?,
            val cloudProfileSnap:
                com.google.firebase.firestore.DocumentSnapshot,
            val cloudProfileConfirmed: Boolean,
            val cloudProfile: FirestoreUserProfile?,
            val cloudStartedMillis: Long,
            val cloudDocHasSetup: Boolean
        ) : ProfileSyncOutcome

        data class Failed(
            val result: Result<Unit>
        ) : ProfileSyncOutcome
    }

    private suspend fun syncProfileWithCloud(
        uid: String,
        profileRef: com.google.firebase.firestore.DocumentReference,
        syncWarnings: MutableList<String>
    ): ProfileSyncOutcome {
        // 1. Sync user profile
        // Round 45 Area A F1: heal the local
        // profile row persisted BEFORE any push
        // snapshot — reminder 99 / negative field
        // stamps rejected the profile push and
        // aborted sync before days/counters ran.
        // Compare-and-upsert: a Settings edit
        // landing in between wins and is re-read.
        val rawLocalProfile = profileDao.getProfile(uid)
        val localProfile = rawLocalProfile?.let { raw ->
            val healed = healedProfileForPush(raw)
            when {
                healed == raw -> raw
                profileDao.upsertProfileIfUnchanged(
                    expected = raw, entity = healed
                ) -> healed
                else -> profileDao.getProfile(uid)
            }
        }
        // Round 45 Area A F1: a rules-denied
        // profile push isolates (warning below,
        // pending stays set) instead of aborting
        // the day/counter pushes behind it.
        var profilePushDenied = false
        // Fix 124 (Round 8 S-P2-3): snapshot the profile BEFORE step 1
        // — the values the push branches below actually send to the
        // cloud. Fix 120 took it AFTER the push, so an edit landing
        // during the push await was captured in the snapshot, the
        // end-of-sync comparison matched, pendingSync was cleared, and
        // the next sync's cloud pull reverted the edit. A pre-push
        // snapshot mismatches on any mid-sync edit, so the stamp below
        // keeps pendingSync and the next sync uploads it. (A branch-1/2
        // upsert already sets pendingSync=false, so falling through to
        // stampLastSyncedAt there is safe.)
        // Round 4 Area A P1: var — the push branches below re-read the
        // row and snapshot the FRESH row they actually push.
        var profileSnapshotBeforePush = localProfile
        // Round 6 Area A P2: destructive decisions are
        // server-only. The default source can answer from the
        // local cache offline: a cached tombstone/missing
        // profile refused sync forever, a cached counter list
        // purged live counters, a cached day list conflicted
        // manual edits. Profile/days/counters now read
        // Source.SERVER — offline sync fails and retries
        // instead of deciding on stale cache.
        val cloudProfileSnap = try {
            profileRef.get(Source.SERVER)
                .awaitSyncRead("profile fetch")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.GET, profileRef.path, auth)
            throw e
        }
        // Round 15 Area A P2-3: a first-ever lastSynced
        // stamp is proof the cloud profile exists (the
        // Fix 112 deleted-elsewhere guard reads it that
        // way). Track confirmation — doc existed at
        // fetch, or a create/heal below succeeded — and
        // never stamp a never-synced profile without it.
        var cloudProfileConfirmed =
            cloudProfileSnap?.exists() == true

        // Round 10 Area A P3-7: a malformed cloud doc (field
        // type mismatch) made toObject throw and poisoned
        // EVERY sync. Guard per document: a malformed profile
        // parses as null but the doc EXISTS — raw field reads
        // below still apply, and the missing-doc branch must
        // not treat it as deleted/missing.
        val cloudProfile = cloudProfileSnap?.let { snap ->
            parseCloudDocOrNull(snap.id) {
                snap.toObject(FirestoreUserProfile::class.java)
            }
        }
        val rawCreatedAtMillis = runCatching { cloudProfileSnap?.getTimestamp("createdAt")?.toDate()?.time }.getOrNull()
            ?: cloudProfile?.createdAt?.toDate()?.time
            ?: 0L
        val rawStartDateMillis = runCatching { cloudProfileSnap?.getTimestamp("startDate")?.toDate()?.time }.getOrNull()
            ?: runCatching { cloudProfileSnap?.getLong("startDate") }.getOrNull()
            ?: runCatching { cloudProfileSnap?.getLong("startedAtMillis") }.getOrNull()
            ?: 0L
        val cloudStartedMillis = boundedCloudMillis(
            listOfNotNull(
                rawStartDateMillis.takeIf { it > 0L },
                rawCreatedAtMillis.takeIf { it > 0L }
            ).minOrNull() ?: 0L
        )
        val rawDailyTarget = runCatching { cloudProfileSnap?.getLong("dailyTarget") }.getOrNull()
            ?: cloudProfile?.dailyTarget
            ?: 0L
        val rawSetupFlag = (runCatching { cloudProfileSnap?.getBoolean("setupCompleted") }.getOrNull() == true) ||
            (runCatching { cloudProfileSnap?.getBoolean("setupComplete") }.getOrNull() == true) ||
            (cloudProfile?.setupCompleted == true)
        val cloudDocHasSetup = (cloudProfileSnap?.exists() == true) && (
            rawSetupFlag ||
                (rawDailyTarget > 0L && (cloudStartedMillis > 0L || cloudProfileSnap?.contains("dailyTarget") == true))
            )

        // Fix 121 (Round 7 S-P2-2 + delete redesign): the account was
        // deleted on another device — its cloud profile is a tombstone
        // (deleted=true, setupCompleted=false). Refuse to sync or
        // recreate anything for it, even on a never-synced device or a
        // backup restore (Fix 112's lastSyncedAtMillis guard could not
        // see those — a never-synced device has lastSyncedAtMillis 0
        // and a restore rebuilds the profile with 0). The tombstone is
        // the cloud-side signal; it outlives the ~1h ID-token window.
        if (cloudProfileSnap?.exists() == true &&
            runCatching { cloudProfileSnap.getBoolean("deleted") }.getOrNull() == true
        ) {
            return ProfileSyncOutcome.Failed(Result.failure(
                IllegalStateException(ACCOUNT_DELETED_ON_ANOTHER_DEVICE_MESSAGE)
            ))
        }

        // Fix 135 (Round 9 B3): re-read the profile — a Settings edit
        // (display name / daily plan / reminders) landing during the
        // cloud fetch await above would be overwritten by the pull
        // branch below (full-row upsert from stale cloud values with
        // pendingSync=false), so the edit would never upload and the
        // next sync would re-pull the cloud copy. If the row changed
        // since the pre-fetch snapshot, skip the pull; the edit stays
        // pending and its own push path uploads it on the next sync.
        val freshLocalProfile = profileDao.getProfile(uid)
        // Round 4 Area A P1: full-row compare, not
        // updatedAt+pending only — a same-millisecond Settings
        // edit was invisible to the old check and the pull/push
        // below used the stale row.

        if (cloudProfileSnap != null && !cloudProfileSnap.exists()) {
            // Fix 112 (Round 6 S6-P1-1): never recreate a cloud profile
            // for an account that has synced before. A missing cloud doc
            // with lastSyncedAtMillis > 0 means the account was deleted
            // on another device — recreating it here would resurrect the
            // deleted data (and its counts would pollute the global total
            // forever). Only a never-synced account (lastSyncedAtMillis
            // == 0) may create its profile. Fail visibly so the stale
            // device tells its user to sign out and sign in again; the
            // days/counters push below never runs after this return.
            if (localProfile != null && localProfile.lastSyncedAtMillis > 0L) {
                return ProfileSyncOutcome.Failed(Result.failure(
                    IllegalStateException(ACCOUNT_DELETED_ON_ANOTHER_DEVICE_MESSAGE)
                ))
            }
            // Round 4 Area A P1: push the FRESH row (re-read after
            // the cloud fetch), never the pre-fetch snapshot — an
            // edit landing during the fetch was overwritten in
            // the cloud by stale values and then cleared as synced.
            val createProfile = freshLocalProfile
            if (createProfile != null && createProfile.setupCompleted &&
                createProfile.lastSyncedAtMillis <= 0L
            ) {
                profileSnapshotBeforePush = createProfile
                val createPayload = mapOf(
                    "userId" to uid,
                    "displayName" to cleanProfileName(createProfile.displayName),
                    "dailyTarget" to createProfile.dailyTarget
                            .coerceIn(1, ONE_CRORE.toInt()).toLong(),
                    "setupCompleted" to true,
                    "reminder1Hour" to createProfile.reminder1Hour.coerceIn(0, 23).toLong(),
                    "reminder1Minute" to createProfile.reminder1Minute.coerceIn(0, 59).toLong(),
                    "reminder2Hour" to createProfile.reminder2Hour.coerceIn(0, 23).toLong(),
                    "reminder2Minute" to createProfile.reminder2Minute.coerceIn(0, 59).toLong(),
                    "remindersEnabled" to createProfile.remindersEnabled,
                    "themeMode" to com.example.ui.theme.AppThemeMode.fromStorageKey(createProfile.themeMode).storageKey,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "startedAtMillis" to createProfile.startedAtMillis.coerceAtLeast(0L),
                    "displayNameUpdatedAtMillis" to createProfile.displayNameUpdatedAtMillis.coerceAtLeast(0L),
                    "dailyTargetUpdatedAtMillis" to createProfile.dailyTargetUpdatedAtMillis.coerceAtLeast(0L),
                    "remindersUpdatedAtMillis" to createProfile.remindersUpdatedAtMillis.coerceAtLeast(0L),
                    "themeUpdatedAtMillis" to createProfile.themeUpdatedAtMillis.coerceAtLeast(0L),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                try {
                    createProfileGuarded(uid, createPayload)
                    cloudProfileConfirmed = true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (e.message?.contains(
                            ACCOUNT_DELETED_ON_ANOTHER_DEVICE_MESSAGE
                        ) != true
                    ) {
                        handleFirestoreError(e, OperationType.CREATE, profileRef.path, auth)
                    }
                    // Round 45 Area A F1: a rules-denied
                    // profile push isolates with an honest
                    // warning — days/counters still sync,
                    // the profile stays pending. Tombstone
                    // and transient failures still abort.
                    if (e.message?.contains(
                            ACCOUNT_DELETED_ON_ANOTHER_DEVICE_MESSAGE
                        ) == true ||
                        !isIsolatablePushFailure(e)
                    ) throw e
                    profilePushDenied = true
                    syncWarnings.add(
                        "Your profile could not be uploaded " +
                            "— the server refused it, so it " +
                            "stays pending on this phone. " +
                            "Your counts still synced. " +
                            "Please contact support if " +
                            "this keeps happening."
                    )
                }
            }
        } else if (cloudProfileSnap != null && cloudProfile != null && cloudDocHasSetup) {
            // Round 6 Area A P2: field-level profile merge.
            // The old whole-row branches meant ANY pending
            // local field pushed every field (reverting a
            // newer plan/reminder edit from another phone),
            // and a non-pending row pulled every field. Now
            // each field group (name / plan / reminders /
            // theme) resolves by its own edit stamp: a pending
            // local field newer than the cloud stamp wins and
            // uploads; everything else takes the cloud value.
            // Legacy rows with no stamps at all keep the old
            // whole-row local-wins behaviour once.
            val cloudUpdatedMillis = boundedCloudMillis(
                runCatching {
                    cloudProfileSnap.getTimestamp("updatedAt")?.toDate()?.time
                }.getOrNull() ?: 0L
            )
            // Absent stamp (older client) = no evidence for
            // that field: a pending local edit wins it rather
            // than losing to the doc's whole-row updatedAt,
            // which any unrelated field push bumps. Once this
            // push lands the stamps, merges are precise.
            fun cloudStamp(key: String): Long? = boundedCloudMillis(
                runCatching { cloudProfileSnap.getLong(key) }.getOrNull() ?: 0L
            ).takeIf { it > 0L }
            val cloudNameStamp = cloudStamp("displayNameUpdatedAtMillis")
            val cloudTargetStamp = cloudStamp("dailyTargetUpdatedAtMillis")
            val cloudRemindersStamp = cloudStamp("remindersUpdatedAtMillis")
            val cloudThemeStamp = cloudStamp("themeUpdatedAtMillis")
            // Round 15 Area A P3-1: merge against the
            // bounded local copy (raw row remains the
            // compare-and-upsert expectation below).
            val local = freshLocalProfile?.let {
                sanitizedLocalProfileForMerge(it)
            }
            // Legacy whole-row win only when NEITHER side
            // carries stamps and the local row is newer than
            // the cloud doc — a stamped cloud field must not
            // lose to an unstamped local row wholesale.
            val legacyLocalWins = local != null && local.pendingSync &&
                local.setupCompleted &&
                local.displayNameUpdatedAtMillis <= 0L &&
                local.dailyTargetUpdatedAtMillis <= 0L &&
                local.remindersUpdatedAtMillis <= 0L &&
                local.themeUpdatedAtMillis <= 0L &&
                cloudNameStamp == null && cloudTargetStamp == null &&
                cloudRemindersStamp == null && cloudThemeStamp == null &&
                local.updatedAtMillis > cloudUpdatedMillis
            fun localFieldWins(localStamp: Long, cloudStamp: Long?): Boolean =
                local != null && local.setupCompleted &&
                    (legacyLocalWins && local.pendingSync ||
                        profileFieldLocalWins(
                            localPending = local.pendingSync,
                            localStamp = localStamp,
                            cloudStamp = cloudStamp,
                            cloudUpdatedMillis = cloudUpdatedMillis
                        ))
            val nameLocalWins = localFieldWins(
                local?.displayNameUpdatedAtMillis ?: 0L, cloudNameStamp
            )
            val targetLocalWins = localFieldWins(
                local?.dailyTargetUpdatedAtMillis ?: 0L, cloudTargetStamp
            )
            val remindersLocalWins = localFieldWins(
                local?.remindersUpdatedAtMillis ?: 0L, cloudRemindersStamp
            )
            val themeLocalWins = localFieldWins(
                local?.themeUpdatedAtMillis ?: 0L, cloudThemeStamp
            ) || (local != null && local.pendingSync && !local.setupCompleted)
            val localStarted = local?.startedAtMillis?.takeIf { it > 0L }
            val cloudStarted = cloudStartedMillis.takeIf { it > 0L }
            val resolvedStartedAt = when {
                localStarted != null && cloudStarted != null ->
                    minOf(localStarted, cloudStarted)
                else -> localStarted ?: cloudStarted ?: 0L
            }
            val cloudTarget = (if (rawDailyTarget > 0L) {
                rawDailyTarget
            } else {
                cloudProfile.dailyTarget
            }).coerceIn(1L, ONE_CRORE).toInt()
            val cloudName = sanitizeCloudName(
                cloudProfile.displayName, local?.displayName ?: "Friend"
            )
            val cloudR1Hour = (runCatching {
                cloudProfileSnap.getLong("reminder1Hour")
            }.getOrNull() ?: cloudProfile.reminder1Hour)
                .coerceIn(0L, 23L).toInt()
            val cloudR1Minute = (runCatching {
                cloudProfileSnap.getLong("reminder1Minute")
            }.getOrNull() ?: cloudProfile.reminder1Minute)
                .coerceIn(0L, 59L).toInt()
            val cloudR2Hour = (runCatching {
                cloudProfileSnap.getLong("reminder2Hour")
            }.getOrNull() ?: cloudProfile.reminder2Hour)
                .coerceIn(0L, 23L).toInt()
            val cloudR2Minute = (runCatching {
                cloudProfileSnap.getLong("reminder2Minute")
            }.getOrNull() ?: cloudProfile.reminder2Minute)
                .coerceIn(0L, 59L).toInt()
            val cloudRemindersEnabled = runCatching {
                cloudProfileSnap.getBoolean("remindersEnabled")
            }.getOrNull() ?: cloudProfile.remindersEnabled
            val rawCloudTheme = runCatching {
                cloudProfileSnap.getString("themeMode")
            }.getOrNull() ?: cloudProfile.themeMode
            val cloudTheme = com.example.ui.theme.AppThemeMode
                .fromStorageKey(rawCloudTheme).storageKey
            val merged = UserProfileEntity(
                userId = uid,
                displayName = if (nameLocalWins) {
                    cleanProfileName(local!!.displayName)
                } else {
                    cloudName
                },
                dailyTarget = if (targetLocalWins) {
                    local!!.dailyTarget.coerceIn(1, ONE_CRORE.toInt())
                } else {
                    cloudTarget
                },
                setupCompleted = true,
                reminder1Hour = if (remindersLocalWins) {
                    local!!.reminder1Hour
                } else {
                    cloudR1Hour
                },
                reminder1Minute = if (remindersLocalWins) {
                    local!!.reminder1Minute
                } else {
                    cloudR1Minute
                },
                reminder2Hour = if (remindersLocalWins) {
                    local!!.reminder2Hour
                } else {
                    cloudR2Hour
                },
                reminder2Minute = if (remindersLocalWins) {
                    local!!.reminder2Minute
                } else {
                    cloudR2Minute
                },
                remindersEnabled = if (remindersLocalWins) {
                    local!!.remindersEnabled
                } else {
                    cloudRemindersEnabled
                },
                startedAtMillis = resolvedStartedAt,
                lastSyncedAtMillis = local?.lastSyncedAtMillis ?: 0L,
                pendingSync = false,
                updatedAtMillis = maxOf(
                    local?.updatedAtMillis ?: 0L, cloudUpdatedMillis
                ),
                themeMode = if (themeLocalWins) {
                    com.example.ui.theme.AppThemeMode
                        .fromStorageKey(local!!.themeMode).storageKey
                } else {
                    cloudTheme
                },
                // Round 7 Area A P2: winning side's stamp
                // only (see mergedProfileStamp).
                displayNameUpdatedAtMillis = mergedProfileStamp(
                    localWins = nameLocalWins,
                    valuesEqual = local != null &&
                        cleanProfileName(local.displayName) == cloudName,
                    localStamp = local?.displayNameUpdatedAtMillis ?: 0L,
                    cloudStamp = cloudNameStamp
                ),
                dailyTargetUpdatedAtMillis = mergedProfileStamp(
                    localWins = targetLocalWins,
                    valuesEqual = local != null &&
                        local.dailyTarget.coerceIn(1, ONE_CRORE.toInt()) == cloudTarget,
                    localStamp = local?.dailyTargetUpdatedAtMillis ?: 0L,
                    cloudStamp = cloudTargetStamp
                ),
                remindersUpdatedAtMillis = mergedProfileStamp(
                    localWins = remindersLocalWins,
                    valuesEqual = local != null &&
                        local.reminder1Hour == cloudR1Hour &&
                        local.reminder1Minute == cloudR1Minute &&
                        local.reminder2Hour == cloudR2Hour &&
                        local.reminder2Minute == cloudR2Minute &&
                        local.remindersEnabled == cloudRemindersEnabled,
                    localStamp = local?.remindersUpdatedAtMillis ?: 0L,
                    cloudStamp = cloudRemindersStamp
                ),
                themeUpdatedAtMillis = mergedProfileStamp(
                    localWins = themeLocalWins,
                    valuesEqual = local != null &&
                        com.example.ui.theme.AppThemeMode
                            .fromStorageKey(local.themeMode).storageKey == cloudTheme,
                    localStamp = local?.themeUpdatedAtMillis ?: 0L,
                    cloudStamp = cloudThemeStamp
                )
            )
            val mergedNeedsPush =
                merged.displayName != cloudName ||
                    merged.dailyTarget != cloudTarget ||
                    merged.reminder1Hour != cloudR1Hour ||
                    merged.reminder1Minute != cloudR1Minute ||
                    merged.reminder2Hour != cloudR2Hour ||
                    merged.reminder2Minute != cloudR2Minute ||
                    merged.remindersEnabled != cloudRemindersEnabled ||
                    merged.themeMode != cloudTheme ||
                    merged.startedAtMillis != (cloudStarted ?: 0L) ||
                    // Stamp-only heal: merged stamps the cloud
                    // doc lacks (or holds older) must upload,
                    // or every later merge re-judges the field
                    // against absent evidence.
                    merged.displayNameUpdatedAtMillis != (cloudNameStamp ?: 0L) ||
                    merged.dailyTargetUpdatedAtMillis != (cloudTargetStamp ?: 0L) ||
                    merged.remindersUpdatedAtMillis != (cloudRemindersStamp ?: 0L) ||
                    merged.themeUpdatedAtMillis != (cloudThemeStamp ?: 0L) ||
                    !cloudProfile.setupCompleted
            val mergedPending = merged.copy(pendingSync = mergedNeedsPush)
            // Compare-and-upsert against the fresh read — an
            // edit landing during the cloud fetch is not
            // overwritten; it stays pending for the next sync
            // and nothing pushes from the stale merge.
            val landed = profileDao.upsertProfileIfUnchanged(
                expected = freshLocalProfile, entity = mergedPending
            )
            if (landed) {
                profileSnapshotBeforePush = mergedPending
                if (mergedNeedsPush) {
                    val updatePayload = mapOf(
                        "startedAtMillis" to merged.startedAtMillis.coerceAtLeast(0L),
                        "displayName" to cleanProfileName(merged.displayName),
                        "dailyTarget" to merged.dailyTarget.coerceIn(1, 10_000_000).toLong(),
                        "setupCompleted" to true,
                        "reminder1Hour" to merged.reminder1Hour.coerceIn(0, 23).toLong(),
                        "reminder1Minute" to merged.reminder1Minute.coerceIn(0, 59).toLong(),
                        "reminder2Hour" to merged.reminder2Hour.coerceIn(0, 23).toLong(),
                        "reminder2Minute" to merged.reminder2Minute.coerceIn(0, 59).toLong(),
                        "remindersEnabled" to merged.remindersEnabled,
                        "themeMode" to merged.themeMode,
                        "displayNameUpdatedAtMillis" to
                            merged.displayNameUpdatedAtMillis.coerceAtLeast(0L),
                        "dailyTargetUpdatedAtMillis" to
                            merged.dailyTargetUpdatedAtMillis.coerceAtLeast(0L),
                        "remindersUpdatedAtMillis" to
                            merged.remindersUpdatedAtMillis.coerceAtLeast(0L),
                        "themeUpdatedAtMillis" to merged.themeUpdatedAtMillis.coerceAtLeast(0L),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                    try {
                        updateProfileGuarded(uid, updatePayload)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (e.message?.contains(
                                ACCOUNT_DELETED_ON_ANOTHER_DEVICE_MESSAGE
                            ) != true
                        ) {
                            handleFirestoreError(
                                e, OperationType.UPDATE, profileRef.path, auth
                            )
                        }
                        // Round 45 Area A F1: a rules-denied
                        // profile push isolates with an honest
                        // warning — days/counters still sync,
                        // the profile stays pending. Tombstone
                        // and transient failures still abort.
                        if (e.message?.contains(
                                ACCOUNT_DELETED_ON_ANOTHER_DEVICE_MESSAGE
                            ) == true ||
                            !isIsolatablePushFailure(e)
                        ) throw e
                        profilePushDenied = true
                        syncWarnings.add(
                            "Your profile could not be uploaded " +
                                "— the server refused it, so it " +
                                "stays pending on this phone. " +
                                "Your counts still synced. " +
                                "Please contact support if " +
                                "this keeps happening."
                        )
                    }
                } else if (
                    cloudProfileRepairFields(
                        cloudProfileSnap?.data, uid
                    ).isNotEmpty()
                ) {
                    // Round 46 Area A F1: nothing to
                    // push, but the cloud doc itself
                    // is type-valid/rules-invalid
                    // (deleted non-bool, deletedAtMillis
                    // negative, userId mismatch, future
                    // createdAt, out-of-range core
                    // fields the merge merely clamped).
                    // Heal it now through the fresh-tx
                    // salvage merge instead of leaving
                    // it to deny the next profile edit
                    // whole-doc forever.
                    try {
                        val healed =
                            healMalformedProfileGuarded(
                                uid, mergedPending
                            )
                        val healedSynced =
                            healed.copy(pendingSync = false)
                        if (profileDao
                                .upsertProfileIfUnchanged(
                                    expected = mergedPending,
                                    entity = healedSynced
                                )
                        ) {
                            profileSnapshotBeforePush =
                                healedSynced
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (e.message?.contains(
                                ACCOUNT_DELETED_ON_ANOTHER_DEVICE_MESSAGE
                            ) != true
                        ) {
                            handleFirestoreError(
                                e, OperationType.UPDATE,
                                profileRef.path, auth
                            )
                        }
                        if (e.message?.contains(
                                ACCOUNT_DELETED_ON_ANOTHER_DEVICE_MESSAGE
                            ) == true ||
                            !isIsolatablePushFailure(e)
                        ) throw e
                        profilePushDenied = true
                        syncWarnings.add(
                            "Your profile could not be uploaded " +
                                "— the server refused it, so it " +
                                "stays pending on this phone. " +
                                "Your counts still synced. " +
                                "Please contact support if " +
                                "this keeps happening."
                        )
                    }
                }
            }
        } else if (cloudProfileSnap != null && freshLocalProfile != null &&
            freshLocalProfile.setupCompleted
        ) {
            // Cloud doc exists without setup (or unparseable).
            // Round 13 Area A P2-1: heal REGARDLESS of
            // pendingSync — a malformed cloud profile with
            // a synced (non-pending) local row fell through
            // every branch and sync reported plain success
            // while the damaged doc stayed unhealed forever.
            // Round 14 Area A P2-1: the heal no longer
            // pushes the local row WHOLE. Re-read the
            // local row fresh, then merge per-field by
            // stamp against the FRESH cloud doc inside
            // one transaction (healMalformedProfileGuarded)
            // — salvageable newer cloud fields survive,
            // unreadable / unstamped fields heal from
            // local, target/reminders coerced.
            val healLocal = profileDao.getProfile(uid)
                ?.takeIf { it.setupCompleted }
            if (healLocal == null) {
                malformedCloudProfileWarning(
                    cloudDocExists = true,
                    cloudProfileParsed = cloudProfile != null,
                    localSetupCompleted = false
                )?.let { syncWarnings.add(it) }
            } else {
                profileSnapshotBeforePush = healLocal
                try {
                    val healed = healMalformedProfileGuarded(
                        uid, healLocal
                    )
                    // Land the merged row locally only if
                    // no edit landed during the heal — a
                    // mid-heal edit stays pending (its
                    // stamp is newer and the next sync
                    // pushes it) instead of being
                    // overwritten by the merge.
                    val healedSynced =
                        healed.copy(pendingSync = false)
                    if (profileDao.upsertProfileIfUnchanged(
                            expected = healLocal,
                            entity = healedSynced
                        )
                    ) {
                        profileSnapshotBeforePush = healedSynced
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (e.message?.contains(
                            ACCOUNT_DELETED_ON_ANOTHER_DEVICE_MESSAGE
                        ) != true
                    ) {
                        handleFirestoreError(
                            e, OperationType.UPDATE,
                            profileRef.path, auth
                        )
                    }
                    // Round 45 Area A F1: a rules-denied
                    // profile push isolates with an honest
                    // warning — days/counters still sync,
                    // the profile stays pending. Tombstone
                    // and transient failures still abort.
                    if (e.message?.contains(
                            ACCOUNT_DELETED_ON_ANOTHER_DEVICE_MESSAGE
                        ) == true ||
                        !isIsolatablePushFailure(e)
                    ) throw e
                    profilePushDenied = true
                    syncWarnings.add(
                        "Your profile could not be uploaded " +
                            "— the server refused it, so it " +
                            "stays pending on this phone. " +
                            "Your counts still synced. " +
                            "Please contact support if " +
                            "this keeps happening."
                    )
                }
            }
        } else {
            // P2-1: no local row to heal from — report the
            // damaged cloud profile instead of plain
            // success (see malformedCloudProfileWarning).
            malformedCloudProfileWarning(
                cloudDocExists = cloudProfileSnap?.exists() == true,
                cloudProfileParsed = cloudProfile != null,
                localSetupCompleted =
                    freshLocalProfile?.setupCompleted == true
            )?.let { syncWarnings.add(it) }
        }
        return ProfileSyncOutcome.Completed(
            profilePushDenied = profilePushDenied,
            profileSnapshotBeforePush = profileSnapshotBeforePush,
            cloudProfileSnap = cloudProfileSnap,
            cloudProfileConfirmed = cloudProfileConfirmed,
            cloudProfile = cloudProfile,
            cloudStartedMillis = cloudStartedMillis,
            cloudDocHasSetup = cloudDocHasSetup
        )
    }

    // Extracted from performSyncWithCloud (JVM 64KB method
    // limit): steps 2-5, daily counts fetch/merge/push.
    // Returns the cloud day map the final phase reads.
    private suspend fun syncDailyCountsWithCloud(
        uid: String,
        countsCollection: CollectionReference,
        syncWarnings: MutableList<String>,
        forceFullHistory: Boolean = false
    ): MutableMap<String, FirestoreDailyCount> {
        // 2. Fetch cloud daily counts.
        // Quota fix (owner order 28 Dec 2026): this used
        // to read the WHOLE daily_counts collection on
        // every sync (Source.SERVER, no limit) — history
        // length times ~15 syncs/day, the single biggest
        // quota cost, breaking the 50k/day free limit at
        // ~75-80 active users. Why the whole history was
        // read: merge other-device counts, adopt manual
        // corrections to old days, heal malformed docs,
        // and restore a fresh phone. None of that needs
        // every day on every sync:
        // - Local Room already holds the full history;
        //   the lifetime total is a local SUM, never
        //   recomputed from this fetch.
        // - Pushes are delta-based on lastSyncedCount and
        //   every push transaction re-reads its own doc
        //   fresh, so a day outside the window still
        //   pushes exactly, never double-counts.
        // - A normal sync therefore reads only the last
        //   8 days (today - 7 .. today; the documentId
        //   lower bound also keeps future-dated docs),
        //   plus any older day that is locally pending
        //   (so its malformed-doc check below still runs
        //   before its push, exactly as before).
        // - The whole history is read when this phone has
        //   no local days (restore), at most once a week
        //   (reconcile: old-day manual corrections from
        //   another phone and malformed-doc healing land
        //   then), or on a manual Sync Now.
        // Residual, accepted: an old-day correction made
        // on another phone can take up to a week to show
        // here unless the user taps Sync Now. The count
        // on this phone is never wrong or doubled by
        // this — it is this phone's own recorded history
        // until the reconcile adopts the correction.
        val nowMillis = System.currentTimeMillis()
        val cutoffKey = historyFetchCutoffKey(LocalDate.now())
        val fullFetch = shouldFetchFullHistory(
            hasLocalDays = dailyDao.hasAnyDay(uid),
            lastFullFetchMillis = lastFullHistoryFetchMillis(uid),
            nowMillis = nowMillis,
            forceFull = forceFullHistory
        )
        val cloudDayDocs: List<DocumentSnapshot> = try {
            if (fullFetch) {
                countsCollection.get(Source.SERVER)
                    .awaitSyncRead("daily counts fetch").documents
            } else {
                val windowDocs = countsCollection
                    .whereGreaterThanOrEqualTo(
                        FieldPath.documentId(), cutoffKey
                    )
                    .get(Source.SERVER)
                    .awaitSyncRead("daily counts fetch").documents
                val windowIds = windowDocs.map { it.id }.toSet()
                val olderPendingKeys = dailyDao.getPendingDays(uid)
                    .map { it.dateKey }
                    .filter {
                        it < cutoffKey && it !in windowIds &&
                            BackupCodec.isValidDateKey(it)
                    }
                    .distinct()
                val olderPendingDocs = olderPendingKeys.mapNotNull { key ->
                    countsCollection.document(key)
                        .get(Source.SERVER)
                        .awaitSyncRead("daily counts fetch")
                        .takeIf { it.exists() }
                }
                windowDocs + olderPendingDocs
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.LIST, countsCollection.path, auth)
            throw e
        }
        // Stamp only after the full fetch actually
        // landed; a failed fetch retries full next sync.
        if (fullFetch) stampFullHistoryFetch(uid, nowMillis)

        // Round 3 Area A P2-5: bound every cloud day field before
        // it can enter Room or be used as a doc id. The doc id is
        // authoritative for the date (a model dateKey disagreeing
        // with it is crafted); invalid dates are skipped entirely.
        // P3-7: skip (and count) malformed day docs instead
        // of failing the whole sync on every run. Their ids
        // are remembered so the push phases below do not read
        // the same malformed doc inside a transaction and
        // throw there instead.
        val malformedDayKeys = mutableSetOf<String>()
        // Round 12 Area A P3-1: invalid-id docs were
        // skipped with no warning at all.
        var invalidDayDocCount = 0
        val salvagedDayModels =
            mutableMapOf<String, FirestoreDailyCount>()
        val cloudByDate = cloudDayDocs.mapNotNull { doc ->
            if (!isValidCloudDateKey(doc.id)) {
                invalidDayDocCount++
                return@mapNotNull null
            }
            // Round 11 Area A P3-3: a malformed doc whose
            // count reads exactly from the raw map is
            // salvaged and healed below; only a count that
            // cannot be read exactly stays malformed (its
            // local row stays pending, and the warning at
            // the end of sync says why instead of plain
            // success forever).
            val parsed = parseCloudDocOrNull(doc.id) {
                doc.toObject(FirestoreDailyCount::class.java)
            }
            // Round 46 Area A F1: a TYPE-valid but
            // RULES-invalid doc (manualEditAtMillis
            // -5, deltaPushIds non-map/>16, userId/
            // dateKey mismatch, future createdAt,
            // count/target/stamp out of range) parses
            // cleanly and never reached the heal —
            // every later push that did not write
            // the damaged field was denied whole-doc
            // and the row stayed pending forever.
            // Judge the whole doc and route it into
            // the same salvage heal; a legit doc
            // judges empty and is untouched.
            val model = if (parsed != null &&
                cloudDayRepairFields(
                    doc.data, uid, doc.id,
                    existingDeltaDeviceKey()
                ).isEmpty()
            ) {
                parsed
            } else {
                salvageCloudDay(doc.id, doc.data)?.also {
                    salvagedDayModels[doc.id] = it
                }
            }
            if (model == null) {
                malformedDayKeys.add(doc.id)
                return@mapNotNull null
            }
            doc.id to model.copy(
                dateKey = doc.id,
                count = model.count.coerceIn(0L, MAX_COUNT),
                clientUpdatedAt = boundedCloudMillis(model.clientUpdatedAt),
                manualEditAtMillis = boundedCloudMillis(model.manualEditAtMillis),
                dailyTarget = sanitizeCloudDailyTarget(model.dailyTarget)
            )
        }.toMap().toMutableMap()
        // Heal BEFORE the push phases: their transactions
        // read count with getLong, which throws on the
        // malformed type that made toObject fail.
        for ((dateKey, salvaged) in salvagedDayModels) {
            // P3-1: the merge snapshot takes the FRESH
            // healed model, not the fetch-time salvage.
            val healedModel = try {
                healMalformedCloudDay(uid, salvaged)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Round 15 Area A P2-1: a tombstone seen
                // by the heal tx is not a malformed doc —
                // abort the sync as deleted-elsewhere.
                if (e.message?.contains(
                        ACCOUNT_DELETED_ON_ANOTHER_DEVICE_MESSAGE
                    ) == true
                ) throw e
                null
            }
            if (healedModel != null) {
                cloudByDate[dateKey] = healedModel
            } else {
                cloudByDate.remove(dateKey)
                malformedDayKeys.add(dateKey)
            }
        }
        if (malformedDayKeys.isNotEmpty()) {
            Log.w(
                "DuroodRepository",
                "sync skipped ${malformedDayKeys.size} malformed " +
                    "daily_counts doc(s): ${malformedDayKeys.take(5)}"
            )
            syncWarnings.add(
                "${malformedDayKeys.size} day record(s) in the cloud " +
                    // Round 38 Area A F2: each shown
                    // id is bounded (they are 10-char
                    // validated date keys today, but
                    // the warning must stay composed-
                    // length-safe even if that
                    // validation ever loosens).
                    "are damaged (${malformedDayKeys.take(3).joinToString(", ") { capErrorDetailText(it, 40) }}) " +
                    "and could not be repaired safely — those days stay " +
                    "pending on this phone. Please contact support."
            )
        }
        invalidCloudDocWarning("day", invalidDayDocCount)
            ?.let { syncWarnings.add(it) }

        // 3. Push explicit manual edits first so intentional reductions stay authoritative.
        // S-P2-1 + Round 5 P1: one transaction per chunk, conflict
        // check inside it on fresh reads (see pushManualDaysToCloudBatch).
        // Round 9 Area A P1: re-check the tombstone before
        // the push phases begin; every push transaction
        // then re-reads the profile atomically inside the
        // tx (see the helpers above), so no extra server
        // read is spent before each phase.
        assertProfileNotTombstoned(uid)
        // Round 45 Area A F1: heal corrupt pending
        // day rows persisted before any push
        // snapshot (see healPendingDaysForPush).
        healPendingDaysForPush(uid)
        val pushedManualDateKeys = mutableSetOf<String>()
        val localDaysBeforeMerge = dailyDao.getAllDays(uid)
        // Round 46 Area A F2: an invalid-dateKey
        // day is quarantined — never pushed (the
        // rules refuse its doc id), kept on the
        // phone, warned once below where every
        // invalid day identity is counted together
        // (Round 47 F2: pending or not).
        val manualEditDays = localDaysBeforeMerge.filter {
            it.isManualEdit && it.pendingSync &&
                it.dateKey !in malformedDayKeys &&
                BackupCodec.isValidDateKey(it.dateKey)
        }
        val conflictedManualDateKeys = pushManualDaysToCloudBatch(
            uid, manualEditDays, countsCollection.path,
            syncWarnings
        )
        for (local in manualEditDays) {
            // Fix 162 (Round 10 L3-P3-2): a conflict-rejected day was
            // never written — never mark it synced, or the edit is
            // lost silently.
            if (local.dateKey in conflictedManualDateKeys) continue
            // Fix 120 (Round 7 S-P2-3): only clear if the row is
            // unchanged since it was read for the push — a second edit
            // to the same day during the batch commit must stay pending.
            // A changed row is NOT added to pushedManualDateKeys, so
            // the merge loop below collects it for the post-merge batch
            // push in this same run.
            val afterPush = dailyDao.getDay(uid, local.dateKey)
            if (afterPush != null && afterPush.count == local.count && afterPush.updatedAtMillis == local.updatedAtMillis) {
                // Fix 144 (Round 9 L3-P1-1): a manual push sets the
                // cloud absolutely, so the row is synced to the
                // pushed count itself.
                // Round 2 Area A P3-10: atomic compare-and-clear.
                dailyDao.markDaySyncedIfUnchangedAnyManual(uid, local.dateKey, local.count, local.updatedAtMillis, local.count, dailyTarget = local.dailyTarget)
                pushedManualDateKeys.add(local.dateKey)
            }
        }

        // 4. Merge cloud days using conflict rules:
        //    - Today: device count wins when a local today row exists; if no local today row exists, pull cloud.
        //    - Past days: the larger count wins; cloud NEVER overwrites local with a smaller number.
        val todayDateKey = LocalDate.now().toString()
        val localMapAfterEdits = dailyDao.getAllDays(uid).associateBy { it.dateKey }.toMutableMap()
        val manualDaysFromMerge = mutableListOf<DailyCountEntity>()
        for ((dateKey, cloudDay) in cloudByDate) {
            if (dateKey in pushedManualDateKeys) continue
            val snapshotLocal = localMapAfterEdits[dateKey]
            // Fix 127 (Round 8 S-P3-2): the loop upserted from the
            // pre-loop snapshot — an edit landing after the snapshot
            // read but before this row's iteration was overwritten by
            // the resolved value. Re-read the row here and resolve
            // from the fresh values, so a mid-sync edit survives.
            val freshLocal = dailyDao.getDay(uid, dateKey)
            val local = if (freshLocal != null && (snapshotLocal == null ||
                freshLocal.count != snapshotLocal.count || freshLocal.updatedAtMillis != snapshotLocal.updatedAtMillis)
            ) freshLocal else snapshotLocal
            if (local != null && local.isManualEdit && local.pendingSync) {
                // Collect for the batch push after the merge loop (S-P2-1) — same
                // authoritative write as before, just not one network call per day.
                manualDaysFromMerge.add(local)
                continue
            }
            val resolved = resolveDailyCountConflict(
                uid = uid,
                dateKey = dateKey,
                todayDateKey = todayDateKey,
                local = local,
                cloudCount = cloudDay.count.coerceIn(0L, MAX_COUNT),
                cloudUpdatedAtMillis = cloudDay.clientUpdatedAt,
                cloudDailyTarget = cloudDay.dailyTarget,
                // Fix 120 (Round 7 S-P2-1): the manual-correction flag.
                cloudManualEditAtMillis = cloudDay.manualEditAtMillis
            ).let { healedDayForPush(it) }
            // Round 45 Area A F1: the resolved row is
            // healed before landing — the resolver
            // could carry a corrupt local target /
            // stamp into a pending row that then
            // pushed raw. Legit rows unchanged.
            if (resolved != local) {
                // Round 3 Area A P2-2: land only if the row is
                // still the snapshot resolved from — a tap/edit in
                // between stays and merges next sync.
                val landed = dailyDao.upsertDayIfUnchanged(
                    expected = local,
                    entity = resolved
                )
                if (landed) localMapAfterEdits[dateKey] = resolved
            }
        }

        // Manual edits that turned pending mid-sync go out in one batch too (S-P2-1).
        val conflictedMergeManualDateKeys = pushManualDaysToCloudBatch(
            uid,
            manualDaysFromMerge.filter { it.dateKey !in malformedDayKeys },
            countsCollection.path, syncWarnings
        )
        for (local in manualDaysFromMerge) {
            // P3-7: a malformed cloud day was never pushed —
            // never mark it synced either.
            if (local.dateKey in malformedDayKeys) continue
            // Fix 162 (Round 10 L3-P3-2): a conflict-rejected day was
            // never written — never mark it synced, or the edit is
            // lost silently.
            if (local.dateKey in conflictedMergeManualDateKeys) continue
            // Fix 120 (Round 7 S-P2-3): same compare-and-clear as
            // above — a further edit during this batch must stay pending.
            val afterPush = dailyDao.getDay(uid, local.dateKey)
            if (afterPush != null && afterPush.count == local.count && afterPush.updatedAtMillis == local.updatedAtMillis) {
                // Fix 144 (Round 9 L3-P1-1): same re-baseline as the
                // pre-merge manual push above.
                // Round 2 Area A P3-10: atomic compare-and-clear.
                dailyDao.markDaySyncedIfUnchangedAnyManual(uid, local.dateKey, local.count, local.updatedAtMillis, local.count, dailyTarget = local.dailyTarget)
                pushedManualDateKeys.add(local.dateKey)
            }
        }

        // 5. Push all remaining pending local days to cloud
        // Fix 115 (Round 6 S6-P2-2): one race-safe transaction per chunk
        // instead of one per day — a long offline stretch needed a round
        // trip per pending day and every run reported "timed out" while
        // converging.
        val pendingDaysRaw = dailyDao.getPendingDays(uid)
            .filter { it.dateKey !in malformedDayKeys }
        // Round 47 Area A F2: count EVERY invalid
        // day identity, not only pending ones — a
        // non-pending quarantined row (never
        // pushed, left out of backups) synced with
        // plain success and no warning. Bounded
        // candidate query + exact re-judge.
        invalidIdentityWarning(
            "day",
            countInvalidDayIdentities(
                dailyDao.getInvalidDayKeyCandidates(
                    uid,
                    BackupCodec.maxValidDateKey(),
                    BackupCodec.MAX_BACKUP_DAYS
                )
            )
        )?.let { syncWarnings.add(it) }
        pushPendingDaysRaceSafeBatch(
            uid,
            pendingDaysRaw.filter {
                BackupCodec.isValidDateKey(it.dateKey)
            },
            countsCollection.path, syncWarnings
        )

        // Ensure all daily counts matching or behind cloud are marked synced
        // Fix R4-S-P3-1 (Round 4): skip manual-edit rows — a History edit
        // or count reduction landing after its row's push pass but before
        // this loop was marked synced without ever being uploaded, and
        // the next sync then reverted it (cloud wins). Manual edits
        // have their own push path and stay pending until it uploads them.
        for ((dateKey, cloudDay) in cloudByDate) {
            val currentLocal = dailyDao.getDay(uid, dateKey)
            // Fix 144 (Round 9 L3-P1-1): only clear a row with no
            // unsynced delta — local.count <= cloud.count is not
            // enough: a row can sit below the cloud total while still
            // holding taps this device never pushed (the other
            // phone's taps pushed the cloud past it). Clearing it
            // would lose those taps; the push step sends the delta.
            val cloudCount = cloudDay.count.coerceIn(0L, MAX_COUNT)
            val baseline = if (currentLocal != null && currentLocal.lastSyncedCount >= 0L) currentLocal.lastSyncedCount else cloudCount
            // Round 5 Area A P2: a pending day TARGET that
            // differs from the cloud snapshot must upload, not
            // be cleared here — a target edit landing after
            // the pending-push pass was marked synced by this
            // loop and reverted by the next pull.
            // Round 6 Area A P2: only a metadata-pending row
            // blocks the clear — a tap-pending row whose
            // target differs from a newer cloud target is
            // count-pending only and clears once its taps land.
            val metadataPending = currentLocal != null &&
                currentLocal.metadataPendingSync &&
                currentLocal.dailyTarget > 0 &&
                currentLocal.dailyTarget != cloudDay.dailyTarget
            if (currentLocal != null && currentLocal.pendingSync && !currentLocal.isManualEdit && !metadataPending && currentLocal.count <= cloudCount && currentLocal.count <= baseline) {
                // Fix 135 (Round 9 B1): atomic compare-and-clear, not
                // the unconditional mark — a manual edit landing between
                // the getDay above and the clear was marked synced
                // without being uploaded, and the next sync reverted it.
                dailyDao.markDaySyncedIfUnchangedWithBaseline(uid, dateKey, currentLocal.count, currentLocal.updatedAtMillis, cloudCount, dailyTarget = currentLocal.dailyTarget)
            }
        }
        return cloudByDate
    }

    // Extracted from performSyncWithCloud (JVM 64KB method
    // limit): step 6, custom counters fetch/merge/push/purge.
    // Returns the cloud counter map the final phase reads.
    private suspend fun syncCustomCountersWithCloud(
        uid: String,
        customCollection: CollectionReference,
        syncStartedAtMillis: Long,
        syncWarnings: MutableList<String>
    ): MutableMap<String, FirestoreCustomCounter> {
        // 6. Sync Custom Counters
        val cloudCustomSnap = try {
            customCollection.get(Source.SERVER)
                .awaitSyncRead("custom counters fetch")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.LIST, customCollection.path, auth)
            throw e
        }

        // Round 3 Area A P2-5: same bounds for cloud counters —
        // doc id authoritative, name/target/timestamps sanitized.
        // P3-7: same per-doc guard for counters. A malformed
        // counter doc is PRESENT in the cloud — its id is
        // remembered so the deleted-elsewhere purges below
        // never hard-delete the local row for it, and the
        // push loops leave it pending instead of reading the
        // malformed doc inside a transaction.
        val malformedCounterIds = mutableSetOf<String>()
        var invalidCounterDocCount = 0
        val salvagedCounterModels =
            mutableMapOf<String, FirestoreCustomCounter>()
        val cloudCustomById = cloudCustomSnap.documents.mapNotNull { doc ->
            if (!isValidCloudCounterId(doc.id)) {
                invalidCounterDocCount++
                return@mapNotNull null
            }
            // Round 11 Area A P3-3: same salvage as days.
            // Round 46 Area A F1: type-valid but
            // rules-invalid counters route into the
            // heal too (day twin above). A locally
            // deleted counter's doc is exempt below
            // — the delete loop removes it whole.
            val parsed = parseCloudDocOrNull(doc.id) {
                doc.toObject(FirestoreCustomCounter::class.java)
            }
            val model = if (parsed != null &&
                cloudCounterRepairFields(
                    doc.data, uid,
                    existingDeltaDeviceKey()
                ).isEmpty()
            ) {
                parsed
            } else {
                salvageCloudCounter(doc.id, doc.data)?.also {
                    salvagedCounterModels[doc.id] = it
                }
            }
            if (model == null) {
                malformedCounterIds.add(doc.id)
                return@mapNotNull null
            }
            doc.id to model.copy(
                id = doc.id,
                name = sanitizeCloudName(model.name, "Counter"),
                targetCount = sanitizeCloudTarget(model.targetCount),
                currentCount = model.currentCount.coerceIn(0L, MAX_COUNT),
                clientUpdatedAt = boundedCloudMillis(model.clientUpdatedAt),
                manualEditAtMillis = boundedCloudMillis(model.manualEditAtMillis)
            )
        }.toMap().toMutableMap()
        for ((counterId, salvaged) in salvagedCounterModels) {
            // Locally deleted: keep the id in the cloud map
            // so the deletion loop below removes the doc —
            // healing it would resurrect the counter, and
            // marking it malformed would strand the doc.
            if (customDao.getCounter(counterId)?.isDeleted == true) {
                continue
            }
            val healedModel = try {
                healMalformedCloudCounter(uid, salvaged)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Round 15 Area A P2-1: tombstone abort,
                // not a malformed doc (see day heal).
                if (e.message?.contains(
                        ACCOUNT_DELETED_ON_ANOTHER_DEVICE_MESSAGE
                    ) == true
                ) throw e
                null
            }
            if (healedModel != null) {
                // P3-1: fresh healed model in the merge
                // snapshot (see the day twin).
                cloudCustomById[counterId] = healedModel
            } else {
                cloudCustomById.remove(counterId)
                malformedCounterIds.add(counterId)
            }
        }
        if (malformedCounterIds.isNotEmpty()) {
            Log.w(
                "DuroodRepository",
                "sync skipped ${malformedCounterIds.size} malformed " +
                    "custom_counters doc(s): ${malformedCounterIds.take(5)}"
            )
            // Round 12 Area A P3-2: a malformed doc whose
            // counter was deleted on this phone is removed
            // by the deletion loop below — it does not
            // "stay pending", so it earns no warning.
            val deletedLocalIds = customDao
                .getAllCountersIncludingDeleted(uid)
                .filter { it.isDeleted }
                .map { it.id }
                .toSet()
            val warnMalformedCount = malformedCounterIds
                .count { it !in deletedLocalIds }
            if (warnMalformedCount > 0) {
                syncWarnings.add(
                    "$warnMalformedCount counter record(s) in the cloud " +
                        "are damaged and could not be repaired safely — " +
                        "those counters stay pending on this phone. " +
                        "Please contact support."
                )
            }
        }
        invalidCloudDocWarning("counter", invalidCounterDocCount)
            ?.let { syncWarnings.add(it) }

        // Round 11 Area A P2-1: a re-created counter that
        // is present in the cloud has landed — the marker
        // has done its job (a later absence is a genuine
        // delete elsewhere again).
        for (counterId in cloudCustomById.keys) {
            clearRecreatedCounter(uid, counterId)
        }

        // Process deletions & manual edits first
        // Fix R5-S-P2-2 (Round 5): the last completed sync's timestamp,
        // read fresh (the profile step may have pulled a newer one from
        // another device). A counter created before it was in the cloud
        // at that sync — a completed sync pushes every pending row, or
        // fails without stamping — so its absence now means another
        // device deleted it. See both push loops below.
        val lastSyncedAtMillis = profileDao.getProfile(uid)?.lastSyncedAtMillis ?: 0L
        val pushedManualCustomIds = mutableSetOf<String>()
        // Round 45 Area A F1: heal corrupt pending
        // counters persisted before manual/merge
        // snapshots (blank/mega name, target,
        // current, stamp wedged every push).
        healPendingCountersForPush(uid)
        val localCustomAll = customDao.getAllCountersIncludingDeleted(uid)
        for (local in localCustomAll) {
            // Round 46 Area A F2: an invalid-id
            // active counter is quarantined (kept,
            // warned below, pending or not — Round
            // 47 F2);
            // its manual push would be refused by
            // the rules' id judge every sync, and
            // the deleted-elsewhere guard below
            // must never hard-delete it for cloud
            // absence. A DELETED invalid-id row
            // keeps the delete path — dropping the
            // local tombstone is the user's own
            // delete intent.
            if (!local.isDeleted &&
                !BackupCodec.isValidId(local.id)
            ) {
                continue
            }
            if (local.isDeleted) {
                // Round 12 Area A P3-2: keep the delete
                // intent for a MALFORMED doc too — it is
                // absent from cloudCustomById, so the doc
                // was never deleted, the tombstone was
                // hard-deleted below, and a later heal
                // resurrected the counter. Delete the doc
                // first; only then drop the tombstone (a
                // delete failure throws and keeps it).
                var deleteDenied = false
                if (deletedCounterCloudDocPresent(
                        inCloudMap =
                            cloudCustomById.containsKey(local.id),
                        inMalformedSet =
                            local.id in malformedCounterIds
                    )
                ) {
                    val docRef = customCollection.document(local.id)
                    try {
                        docRef.delete()
                            .awaitSyncWrite("counter delete")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        handleFirestoreError(e, OperationType.DELETE, docRef.path, auth)
                        // Round 45 Area A F1: a denied
                        // delete isolates — the
                        // tombstone stays for retry,
                        // other counters still sync.
                        if (!isIsolatablePushFailure(e)) {
                            throw e
                        }
                        deleteDenied = true
                        syncWarnings.add(
                            "A deleted counter could not " +
                                "be removed from the " +
                                "server yet — it stays " +
                                "deleted on this phone " +
                                "and will retry. Please " +
                                "contact support if this " +
                                "keeps happening."
                        )
                    }
                }
                if (deleteDenied) continue
                customDao.hardDeleteCounter(local.id)
                clearManualEditConflict(uid, counterConflictKey(local.id))
            } else if (local.id in malformedCounterIds) {
                // P3-7: cloud doc exists but is malformed —
                // leave the local row pending and untouched.
                continue
            } else if (local.isManualEdit && local.pendingSync) {
                // Round 3 Area A P1-3: baseline -1 = never pushed,
                // so cloud absence cannot mean deleted-elsewhere —
                // same guard the pending loop got in Round 2. A
                // manual edit on a never-synced counter was being
                // hard-deleted by its first sync.
                if (!cloudCustomById.containsKey(local.id) && lastSyncedAtMillis > 0L && local.createdAtMillis < lastSyncedAtMillis && local.lastSyncedCount >= 0L && !isRecreatedCounter(uid, local.id)) {
                    // Fix R5-S-P2-2 (Round 5): deleted on another device.
                    // Recreating the doc via set() would resurrect the
                    // counter, and the merge loop would then bring it
                    // back on the deleting device too. The delete wins:
                    // drop the local row instead of pushing it.
                    customDao.hardDeleteCounter(local.id)
                    clearManualEditConflict(uid, counterConflictKey(local.id))
                } else {
                    val pushOutcome = try {
                        pushCustomCounterToCloud(uid, local, customCollection.path, isManualEdit = true)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // Round 45 Area A F1: denied
                        // counter isolates; the rest
                        // still sync. It counts as
                        // handled so the merge loop
                        // cannot revert the edit.
                        if (e.message?.contains(
                                ACCOUNT_DELETED_ON_ANOTHER_DEVICE_MESSAGE
                            ) == true ||
                            !isIsolatablePushFailure(e)
                        ) throw e
                        syncWarnings.add(
                            "The counter " +
                                capErrorDetailText(
                                    healedCounterName(local.name),
                                    80
                                ) +
                                " could not be uploaded — " +
                                "the server refused it, " +
                                "so it stays pending on " +
                                "this phone. Please " +
                                "contact support if this " +
                                "keeps happening."
                        )
                        pushedManualCustomIds.add(local.id)
                        continue
                    }
                    val finalCount = pushOutcome.finalCount
                    // Fix 186 (Lane B audit, 1 Dec): three-way
                    // reconciliation — a reduction landing during the
                    // await stays pending (never cleared unpushed).
                    // The id stays in pushedManualCustomIds either
                    // way: a changed manual row must NOT go through
                    // the merge loop below (its maxOf would revert
                    // the new reduction); it waits for the next
                    // sync's manual push.
                    // Round 4 Area A P2: null = conflicted —
                    // never reconcile/mark synced; the id still
                    // counts as handled so the merge loop below
                    // cannot revert the blocked edit via maxOf.
                    if (finalCount != null) {
                        reconcilePushedCounter(
                            local, finalCount,
                            pushOutcome.landedAlready,
                            pushOutcome.deltaClaimed
                        )
                        clearRecreatedCounter(uid, local.id)
                    }
                    pushedManualCustomIds.add(local.id)
                }
            }
        }

        // Merge cloud custom counters (name, targetCount, and currentCount) without overwriting local counts with smaller cloud numbers
        val localCustomMap = customDao.getActiveCounters(uid).associateBy { it.id }.toMutableMap()
        // Round 11 Area A P3-2: cloud pull respects the
        // cap too — distinct local + cloud sets used to
        // merge past 1,000 active and break backup export.
        // Round 12 Area A P3-4: the cap check is atomic
        // with the insert (insertCounterIfUnderCap), not
        // a snapshot count from before the loop — a local
        // create landing mid-pull no longer slips past.
        var capSkippedCloudCounters = 0
        // Round 13 Area A P3-3: other-account skips are
        // counted and warned, not silent.
        var otherAccountCloudCounters = 0
        for ((counterId, cloudCounter) in cloudCustomById) {
            if (counterId in pushedManualCustomIds) continue
            val snapshotLocal = localCustomMap[counterId]
            // Fix 127 (Round 8 S-P3-2): same stale-snapshot hazard as
            // the days loop — re-read the row and resolve from the
            // fresh values, so a rename / target / count edit landing
            // mid-sync is not overwritten by the merge.
            val freshLocal = customDao.getCounter(counterId)
            if (freshLocal?.isDeleted == true) continue
            // Round 3 Area A P2-4: a row owned by ANOTHER user on
            // this phone must never be stolen by the merge — the
            // local==null insert below re-owned it to this uid.
            if (freshLocal != null && freshLocal.userId != uid) {
                otherAccountCloudCounters++
                continue
            }
            val local = if (freshLocal != null && freshLocal.userId == uid && (snapshotLocal == null ||
                freshLocal.currentCount != snapshotLocal.currentCount || freshLocal.updatedAtMillis != snapshotLocal.updatedAtMillis ||
                freshLocal.name != snapshotLocal.name || freshLocal.targetCount != snapshotLocal.targetCount)
            ) freshLocal else snapshotLocal
            // Fix 123 (Round 8 S-P2-1): mirror the days loop — a manual
            // row still pending at merge time must not go through the
            // merge's maxOf: a reduction that landed after the manual
            // loop's snapshot would be reverted in this same sync and
            // never pushed. It stays pending; the pending loop below
            // pushes it with the flag in this same run.
            if (local != null && local.isManualEdit && local.pendingSync) continue
            val wasDeletedLocally = localCustomAll.any { it.id == counterId && it.isDeleted }
            if (wasDeletedLocally) continue
            val cloudUpdatedMillis = boundedCloudMillis(
                maxOf(
                    cloudCounter.clientUpdatedAt,
                    cloudCounter.updatedAt?.toDate()?.time ?: 0L
                )
            )
            if (local == null) {
                val inserted = CustomCounterEntity(
                    id = counterId,
                    userId = uid,
                    name = cloudCounter.name,
                    targetCount = cloudCounter.targetCount.coerceAtLeast(1L),
                    currentCount = cloudCounter.currentCount.coerceIn(0L, MAX_COUNT),
                    pendingSync = false,
                    isManualEdit = false,
                    isDeleted = false,
                    createdAtMillis = cloudUpdatedMillis,
                    updatedAtMillis = cloudUpdatedMillis,
                    // Fix 186: a pulled-down counter is fully synced
                    // — its baseline is the cloud count.
                    lastSyncedCount = cloudCounter.currentCount.coerceIn(0L, MAX_COUNT)
                )
                // Round 3 Area A P2-2/P2-4: insert only if still
                // absent (and never over another user's row).
                // P3-4: cap recount inside the same
                // transaction as the insert.
                when (customDao.insertCounterIfUnderCap(
                    inserted, MAX_CUSTOM_COUNTERS
                )) {
                    1 -> localCustomMap[counterId] = inserted
                    0 -> capSkippedCloudCounters++
                    else -> {
                        // Appeared meanwhile. Same account:
                        // next sync merges it. Another
                        // account's row: P3-3 — count it
                        // for the warning below instead of
                        // skipping silently forever.
                        val appeared = customDao.getCounter(counterId)
                        if (appeared != null &&
                            appeared.userId != uid
                        ) {
                            otherAccountCloudCounters++
                        }
                    }
                }
            } else {
                val cloudName = cloudCounter.name.ifBlank { local.name }
                val cloudTarget = cloudCounter.targetCount.coerceAtLeast(1L)
                val cloudCount = cloudCounter.currentCount.coerceIn(0L, MAX_COUNT)

                // Fix 118 (Round 6 S6-P3-9): a local rename/target edit
                // made after the last successful sync must not lose to
                // a STALE cloud copy. The old rule preferred the cloud
                // whenever the row was already pushed (!pendingSync),
                // even when the cloud copy had not changed since the
                // last sync — so a rename lost silently to older cloud
                // metadata. The cloud only wins when it actually
                // changed since the last sync; a genuine two-phone
                // conflict (both changed) still resolves by timestamp.
                // Round 5 Area A P2: pending local metadata
                // must upload — it never loses the merge. The
                // old rule let a newer cloud clientUpdatedAt
                // win, but that stamp is bumped by ANY tap
                // push from another phone, so a pending rename
                // was reverted by an unrelated count push
                // carrying the old name. Cloud metadata wins
                // only over a non-pending local row, and only
                // when it changed since the last sync
                // (Fix 118).
                // Round 6 Area A P2: metadata-pending, not
                // any-pending — a tap-only pending counter no
                // longer blocks (and then reverts) a cloud
                // rename with its stale local name.
                val preferCloudMetadata = preferCloudCounterMetadata(
                    localMetadataPending = local.metadataPendingSync,
                    cloudUpdatedMillis = cloudUpdatedMillis,
                    lastSyncedAtMillis = lastSyncedAtMillis
                )
                // Round 45 Area A F1: corrupt local
                // metadata with no pending intent
                // loses to the cloud value instead of
                // becoming a pending blank/mega push
                // that wedges; a metadata-pending
                // corrupt value heals bounded.
                val resolvedName = if (
                    preferCloudMetadata ||
                    (nameNeedsHeal(local.name) &&
                        !local.metadataPendingSync)
                ) {
                    cloudName
                } else {
                    healedCounterName(local.name)
                }
                val resolvedTarget = if (
                    preferCloudMetadata ||
                    (local.targetCount !in 1L..MAX_COUNT &&
                        !local.metadataPendingSync)
                ) {
                    cloudTarget.coerceIn(1L, MAX_COUNT)
                } else {
                    local.targetCount.coerceIn(1L, MAX_COUNT)
                }
                // Fix 186 (Lane B audit, 1 Dec): count resolution
                // lives in resolveCustomCounterCount (same three rules
                // as days) — a manual correction on another phone wins
                // when its flag is newer; a row holding taps this
                // device never pushed keeps its local count + pending
                // flag instead of being overwritten by maxOf (the old
                // code lost the second phone's taps here); otherwise
                // the larger count wins.
                val resolved = resolveCustomCounterCount(
                    local = local,
                    cloudCount = cloudCount,
                    cloudUpdatedAtMillis = cloudUpdatedMillis,
                    cloudManualEditAtMillis = cloudCounter.manualEditAtMillis
                )
                val resolvedCount = resolved.count
                val resolvedUpdatedMillis = if (
                    stampNeedsHeal(resolved.updatedAtMillis)
                ) {
                    healedWriteStamp(
                        System.currentTimeMillis()
                    )
                } else {
                    resolved.updatedAtMillis
                }

                // Fix 186: the pending flag comes from the resolver,
                // not from resolvedCount > cloudCount — a row holding
                // unsynced taps while sitting BELOW the cloud total
                // (local > baseline, local < cloud: the other phone
                // pushed past it) must stay pending, or its delta
                // would never be pushed and the taps would sit
                // un-uploaded forever. Metadata diffs upload too.
                val metadataNeedsUpload =
                    resolvedName != cloudName || resolvedTarget != cloudTarget
                val needsUploadToCloud = resolved.pendingSync ||
                    metadataNeedsUpload

                val localFieldsChanged = resolvedName != local.name ||
                    resolvedTarget != local.targetCount ||
                    resolvedCount != local.currentCount

                if (localFieldsChanged || local.pendingSync != needsUploadToCloud || local.isManualEdit || resolved.lastSyncedCount != local.lastSyncedCount || local.metadataPendingSync != metadataNeedsUpload || resolvedUpdatedMillis != local.updatedAtMillis) {
                    val updated = local.copy(
                        name = resolvedName,
                        targetCount = resolvedTarget,
                        currentCount = resolvedCount,
                        pendingSync = needsUploadToCloud,
                        isManualEdit = false,
                        updatedAtMillis = resolvedUpdatedMillis,
                        lastSyncedCount = resolved.lastSyncedCount,
                        metadataPendingSync = metadataNeedsUpload
                    )
                    // Round 3 Area A P2-2: compare-and-upsert —
                    // a tap/rename landing mid-merge survives.
                    if (customDao.upsertCounterIfUnchanged(expected = local, entity = updated)) {
                        localCustomMap[counterId] = updated
                    }
                }
            }
        }

        if (capSkippedCloudCounters > 0) {
            syncWarnings.add(
                "$capSkippedCloudCounters counter(s) from the cloud were " +
                    "not downloaded — the limit is $MAX_CUSTOM_COUNTERS " +
                    "custom counters. Delete a counter on this phone " +
                    "and sync again to bring them down."
            )
        }
        otherAccountCounterWarning(otherAccountCloudCounters)
            ?.let { syncWarnings.add(it) }

        // Round 45 Area A F1: heal rows the merge
        // just made pending too, before their
        // push snapshot.
        // Round 46 Area A F2/F3: an invalid-id
        // counter is quarantined (skipped with a
        // warning, kept on the phone — the rules
        // refuse its doc id on every push), and a
        // row re-owned/vanished since the snapshot
        // is skipped, never pushed under this uid.
        val pendingCountersRaw =
            customDao.getPendingCounters(uid)
                .filter {
                    !it.isDeleted &&
                        it.id !in malformedCounterIds
                }
        // Round 47 Area A F2: every ACTIVE invalid
        // counter identity counts, pending or not
        // (day twin above) — bounded candidate
        // query + exact re-judge.
        invalidIdentityWarning(
            "counter",
            countInvalidCounterIdentities(
                customDao
                    .getInvalidCounterIdCandidates(
                        uid,
                        BackupCodec.MAX_BACKUP_DAYS
                    )
            )
        )?.let { syncWarnings.add(it) }
        val pendingCustom = pendingCountersRaw
            .filter { BackupCodec.isValidId(it.id) }
            .mapNotNull { healCounterRowForPush(it) }
        for (pending in pendingCustom) {
            // Round 2 Area A P1-2: baseline -1 = never pushed, so
            // cloud absence cannot mean deleted-elsewhere (e.g. it
            // was created during the previous sync, after that
            // sync's cloud fetch but before its stamp).
            if (!cloudCustomById.containsKey(pending.id) && lastSyncedAtMillis > 0L && pending.createdAtMillis < lastSyncedAtMillis && pending.lastSyncedCount >= 0L && !isRecreatedCounter(uid, pending.id)) {
                // Fix R5-S-P2-2 (Round 5): same resurrection guard as the
                // manual-edit loop above — a pending row created before
                // the last completed sync was in the cloud then, so its
                // absence now means another device deleted it. Drop it
                // locally instead of recreating it via set().
                customDao.hardDeleteCounter(pending.id)
                clearManualEditConflict(uid, counterConflictKey(pending.id))
                continue
            }
            // Fix 123 (Round 8 S-P2-2): the pending loop is the catch-all
            // for rows still pending after the merge — including manual
            // rows whose edit landed after the merge snapshot. Push them
            // WITH the flag, or the other phone's merge reverts the
            // reduction via maxOf. (The manual loop above already passes
            // isManualEdit = true; this loop used to drop it.)
            val pushOutcome = try {
                pushCustomCounterToCloud(uid, pending, customCollection.path, isManualEdit = pending.isManualEdit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Round 45 Area A F1: denied counter
                // isolates (see manual loop); it
                // counts as pushed-handled so the
                // deleted-elsewhere purge below
                // cannot drop it for cloud absence.
                if (e.message?.contains(
                        ACCOUNT_DELETED_ON_ANOTHER_DEVICE_MESSAGE
                    ) == true ||
                    !isIsolatablePushFailure(e)
                ) throw e
                syncWarnings.add(
                    "The counter " +
                        capErrorDetailText(
                            healedCounterName(pending.name),
                            80
                        ) +
                        " could not be uploaded — " +
                        "the server refused it, " +
                        "so it stays pending on " +
                        "this phone. Please " +
                        "contact support if this " +
                        "keeps happening."
                )
                pushedManualCustomIds.add(pending.id)
                continue
            }
            val finalCount = pushOutcome.finalCount
            // Fix 186 (Lane B audit, 1 Dec): three-way
            // reconciliation — an edit landing during the await stays
            // pending; a row the cloud overtook adopts the cloud
            // count instead of being marked synced below it.
            if (finalCount != null) {
                reconcilePushedCounter(
                    pending, finalCount,
                    pushOutcome.landedAlready,
                    pushOutcome.deltaClaimed
                )
                clearRecreatedCounter(uid, pending.id)
            }
            // Fix R3-S-P2-1 (Round 3): record ids pushed in THIS sync.
            // The Fix-79 purge below runs against the pre-push snapshot
            // (cloudCustomById) and checks pendingSync AFTER this loop
            // cleared it — without this, a counter created on this
            // phone was hard-deleted by its own first sync.
            pushedManualCustomIds.add(pending.id)
        }

        // Ensure all custom counters matching or behind cloud are marked synced
        // Fix R4-S-P3-1 (Round 4): skip manual-edit rows — a rename or
        // count reduction landing mid-sync was marked synced without
        // being uploaded, and the next sync reverted it. Manual edits
        // have their own push path and stay pending until it uploads them.
        for ((counterId, cloudCounter) in cloudCustomById) {
            val currentLocal = customDao.getCounter(counterId)
            // Fix 186 (Lane B audit, 1 Dec): only clear a row with no
            // unsynced delta — mirroring the days ensure loop (Fix
            // 144). A row can sit below the cloud total while still
            // holding taps this device never pushed; clearing it
            // would lose those taps.
            val cloudCount = cloudCounter.currentCount.coerceIn(0L, MAX_COUNT)
            val baseline = if (currentLocal != null && currentLocal.lastSyncedCount >= 0L) currentLocal.lastSyncedCount else cloudCount
            // Round 5 Area A P2: same metadata guard as the
            // days ensure loop — a rename/target edit landing
            // after the pending-push pass must upload on the
            // next sync, not be cleared here unpushed.
            val metadataPending = currentLocal != null &&
                currentLocal.metadataPendingSync &&
                (currentLocal.name != cloudCounter.name ||
                    currentLocal.targetCount != cloudCounter.targetCount.coerceAtLeast(1L))
            if (currentLocal != null && currentLocal.pendingSync && !currentLocal.isManualEdit && !metadataPending && currentLocal.currentCount <= cloudCount && currentLocal.currentCount <= baseline) {
                // Fix 135 (Round 9 B1): atomic compare-and-clear, same
                // as the days loop above — a rename or count reduction
                // landing between the read and the clear stays pending.
                customDao.markCounterSyncedIfUnchangedWithBaseline(counterId, currentLocal.currentCount, currentLocal.updatedAtMillis, cloudCount, name = currentLocal.name, targetCount = currentLocal.targetCount)
            }
        }

        // Fix R2-S-P2-1 (Round 2): a counter deleted on another device
        // is absent from this server list. A locally-active, non-pending
        // counter missing from cloud was deleted elsewhere — drop it, or
        // it lingers forever and one tap on it resurrects it in the
        // cloud. Pending rows are skipped: a counter created on this
        // phone and not yet pushed is also absent from cloud,
        // legitimately. Runs only on a server-confirmed list — a cached
        // snapshot must never delete local counters.
        // Fix R3-S-P2-1 (Round 3): ids pushed in THIS sync are also
        // skipped — the snapshot above predates the push, and the push
        // already cleared their pendingSync, so the pending guard
        // alone protects nothing.
        if (!cloudCustomSnap.metadata.isFromCache) {
            val cloudIds = cloudCustomById.keys
            for (local in customDao.getActiveCounters(uid)) {
                if (!local.pendingSync && local.id !in cloudIds && local.id !in pushedManualCustomIds &&
                    local.id !in malformedCounterIds &&
                    // Round 46 Area A F2: a quarantined
                    // invalid-id counter is absent from
                    // the cloud by construction — never
                    // purge it as deleted-elsewhere.
                    BackupCodec.isValidId(local.id) &&
                    // Round 11 Area A P2-1: a restored
                    // (re-created) counter is never purged
                    // for cloud absence.
                    !isRecreatedCounter(uid, local.id) &&
                    local.createdAtMillis < syncStartedAtMillis
                ) {
                    customDao.hardDeleteCounter(local.id)
                    clearManualEditConflict(uid, counterConflictKey(local.id))
                }
            }
        }
        return cloudCustomById
    }

    /**
     * S-P2-1 (SM-A1) + Round 5 Area A P1: push authoritative
     * manual-edit days in ONE transaction per chunk instead of one
     * network call per day — and, since Round 5, instead of a
     * WriteBatch checked against a stale snapshot. Days are marked
     * synced only after the transaction commits; a failed commit
     * throws, the sync aborts, and the next sync retries.
     */
    /**
     * Fix 162 (Round 10 L3-P3-2): a manual day edit starts from the cloud
     * count this phone last agreed with — the row's lastSyncedCount
     * (the delta-sync baseline, Fix 144). If the cloud count has moved
     * since that baseline, another device changed the same day, and this
     * phone's absolute set would silently overwrite it. The write is
     * REJECTED instead: the row stays pending + manual, and the conflict
     * is recorded so the user is told (MainViewModel.triggerSync drains
     * takeNewManualEditConflicts) instead of the edit dying quietly.
     * The block persists in SharedPreferences until the user edits that
     * day again — the re-edit re-bases the row to the stored cloud count,
     * so a deliberate re-asserted edit uploads on the next sync, while a
     * further cloud change conflicts again instead of overwriting.
     * The block itself is re-derived on every sync from the fresh cloud
     * read, so a conflict found by a background SyncWorker surfaces on
     * the next foreground sync too.
     */
    data class ManualEditConflict(
        // Day dateKey, or "counter:<id>" for a custom counter
        // (Round 4 Area A P2 — counters share the day conflict store).
        val dateKey: String,
        val localCount: Long,
        val cloudCount: Long,
        // Round 2 Area A P2-4: which account the conflict belongs to,
        // so draining can mark exactly that block as surfaced.
        val userId: String = "",
        // Human label for the message (counter name); blank = dateKey.
        val label: String = ""
    )

    private val manualEditConflictPrefsName = "one_crore_manual_edit_conflicts"
    private val manualEditConflictLock = Any()
    // Conflicts detected by the most recent sync run(s), not yet surfaced.
    private val newManualEditConflicts = mutableListOf<ManualEditConflict>()

    private fun conflictPrefsKey(uid: String, dateKey: String) = "$uid|$dateKey"

    private fun getBlockedManualEditCloudCount(uid: String, dateKey: String): Long? {
        val prefs = appContext?.getSharedPreferences(manualEditConflictPrefsName, Context.MODE_PRIVATE)
            ?: return null
        return prefs.safeGetLong(conflictPrefsKey(uid, dateKey), -1L).takeIf { it >= 0L }
    }

    // Round 2 Area A P2-4: "surfaced" marker per blocked day — the
    // cloud count the user was already told about. A background
    // SyncWorker instance records the block in prefs but its
    // in-memory list dies with it; the foreground instance must
    // still surface it once (old code returned early on the prefs
    // block and never recorded, so the user was never told), and
    // must not re-surface it on every later sync.
    private fun surfacedPrefsKey(uid: String, dateKey: String) = "$uid|$dateKey|surfaced"

    private fun getSurfacedManualEditCloudCount(uid: String, dateKey: String): Long? {
        val prefs = appContext?.getSharedPreferences(manualEditConflictPrefsName, Context.MODE_PRIVATE)
            ?: return null
        return prefs.safeGetLong(surfacedPrefsKey(uid, dateKey), -1L).takeIf { it >= 0L }
    }

    private fun recordManualEditConflict(
        uid: String, dateKey: String, localCount: Long, cloudCount: Long,
        label: String = ""
    ) {
        appContext?.getSharedPreferences(manualEditConflictPrefsName, Context.MODE_PRIVATE)
            ?.edit()?.putLong(conflictPrefsKey(uid, dateKey), cloudCount)?.apply()
        // Already told the user about this exact cloud count — do
        // not queue the message again.
        if (getSurfacedManualEditCloudCount(uid, dateKey) == cloudCount) return
        synchronized(manualEditConflictLock) {
            if (newManualEditConflicts.none { it.dateKey == dateKey && it.userId == uid }) {
                newManualEditConflicts.add(ManualEditConflict(dateKey, localCount, cloudCount, uid, label))
            }
        }
        Log.w(
            "ManualEditConflict",
            "manual edit to $dateKey rejected: cloud=$cloudCount, baseline/local=${localCount}; kept pending until re-edit"
        )
    }

    private fun clearManualEditConflict(uid: String, dateKey: String) {
        // Round 5 Area A P2: a queued-but-unshown conflict for a
        // block that just cleared (applied / re-based) must not
        // surface as "not uploaded" afterwards.
        synchronized(manualEditConflictLock) {
            newManualEditConflicts.removeAll { it.userId == uid && it.dateKey == dateKey }
        }
        appContext?.getSharedPreferences(manualEditConflictPrefsName, Context.MODE_PRIVATE)
            ?.edit()
            ?.remove(conflictPrefsKey(uid, dateKey))
            ?.remove(surfacedPrefsKey(uid, dateKey))
            ?.apply()
    }

    /**
     * Round 3 Area A P3: peek without draining/marking. The caller
     * shows the message first, then calls
     * [markManualEditConflictsSurfaced] — marking at drain time meant
     * a cancellation (or a silent path) between drain and display
     * marked the conflict told when the user never saw it.
     */
    fun peekNewManualEditConflicts(): List<ManualEditConflict> =
        synchronized(manualEditConflictLock) { newManualEditConflicts.toList() }

    // Round 6 Area A P3: account deletion clears every conflict
    // block/queued message for the uid — they otherwise leaked in
    // prefs and could surface for a later account session.
    private fun clearAllManualEditConflicts(uid: String) {
        synchronized(manualEditConflictLock) {
            newManualEditConflicts.removeAll { it.userId == uid }
        }
        val prefs = appContext?.getSharedPreferences(
            manualEditConflictPrefsName, Context.MODE_PRIVATE
        ) ?: return
        val editor = prefs.edit()
        for (key in prefs.all.keys) {
            if (key.startsWith("$uid|")) editor.remove(key)
        }
        editor.apply()
    }

    /** Drain + mark surfaced. Prefer peek -> show -> mark. */
    fun takeNewManualEditConflicts(): List<ManualEditConflict> {
        val out = peekNewManualEditConflicts()
        markManualEditConflictsSurfaced(out)
        return out
    }

    fun markManualEditConflictsSurfaced(conflicts: List<ManualEditConflict>) {
        if (conflicts.isEmpty()) return
        synchronized(manualEditConflictLock) {
            newManualEditConflicts.removeAll(conflicts.toSet())
        }
        // Round 2 Area A P2-4: mark each block surfaced (persisted)
        // so a later sync — in this or another instance — does not
        // tell them again for the same cloud count. A further cloud
        // move re-surfaces.
        val prefs = appContext?.getSharedPreferences(manualEditConflictPrefsName, Context.MODE_PRIVATE)
        if (prefs != null) {
            val editor = prefs.edit()
            for (conflict in conflicts) {
                if (conflict.userId.isNotBlank()) {
                    editor.putLong(surfacedPrefsKey(conflict.userId, conflict.dateKey), conflict.cloudCount)
                }
            }
            editor.apply()
        }
    }

    // A re-edit of a conflict-blocked day is the user re-asserting the
    // change after being told the cloud moved: re-base the row to the
    // cloud count recorded at conflict time, so the next sync's check
    // passes and the new edit uploads. If the cloud moved AGAIN since,
    // the next sync conflicts again instead of overwriting.
    private suspend fun rebaseConflictBlockedDay(uid: String, dateKey: String) {
        val cloudCount = getBlockedManualEditCloudCount(uid, dateKey) ?: return
        dailyDao.updateLastSyncedCount(uid, dateKey, cloudCount)
        clearManualEditConflict(uid, dateKey)
    }

    // Round 4 Area A P2: custom-counter twin of the day conflict
    // check. A manual counter edit (increase or reduction typed in
    // the edit dialog) absolute-set the cloud count with NO baseline
    // check, silently overwriting taps another phone had pushed
    // since this row's baseline. Same rule as days (Fix 162): cloud
    // moved since baseline -> reject, keep pending+manual, tell the
    // user; re-editing the counter re-bases it.
    internal fun counterConflictKey(counterId: String) = "counter:$counterId"

    internal fun isManualCounterConflicted(
        uid: String,
        counter: CustomCounterEntity,
        cloudCount: Long,
        record: Boolean = true,
        // Round 6 Area A P3: inside a transaction the stale-block
        // clear is also a side effect (prefs + queued-message
        // removal) — collect the key and clear after commit.
        collectStaleClears: MutableList<String>? = null
    ): Boolean {
        val key = counterConflictKey(counter.id)
        // Round 5 Area A P2: cloud already equals the manual
        // edit — it is APPLIED, not conflicted (another device
        // set the same value, or the cloud moved onto it). The
        // old block kept it pending forever until a re-edit, and
        // the stale prefs block then re-based that re-edit to a
        // wrong baseline. Clear the block and let the push land.
        if (cloudCount == counter.currentCount) {
            if (collectStaleClears != null) {
                collectStaleClears.add(key)
            } else {
                clearManualEditConflict(uid, key)
            }
            return false
        }
        val blockedCloudCount = getBlockedManualEditCloudCount(uid, key)
        if (blockedCloudCount != null) {
            if (record) {
                // Cluster A fix: a check that finds the cloud
                // back AT the baseline is not a new cloud move —
                // re-recording it overwrote the blocked cloud
                // count (550) with the baseline (500), so the
                // re-edit re-based to 500 and over-pushed +50.
                // Keep the recorded blocked count then; a cloud
                // that moved again (still off-baseline) refreshes
                // it, as before.
                val effectiveCloudCount =
                    if (cloudCount == counter.lastSyncedCount) {
                        blockedCloudCount
                    } else {
                        cloudCount
                    }
                recordManualEditConflict(
                    uid, key, counter.currentCount,
                    effectiveCloudCount, counter.name
                )
            }
            return true
        }
        if (counter.lastSyncedCount < 0L) return false
        if (cloudCount == counter.lastSyncedCount) return false
        if (record) {
            recordManualEditConflict(uid, key, counter.currentCount, cloudCount, counter.name)
        }
        return true
    }

    private suspend fun rebaseConflictBlockedCounter(uid: String, counterId: String) {
        val key = counterConflictKey(counterId)
        val cloudCount = getBlockedManualEditCloudCount(uid, key) ?: return
        customDao.updateCounterLastSyncedCount(counterId, cloudCount)
        clearManualEditConflict(uid, key)
    }

    // True when this manual day must NOT be written: the cloud count
    // moved since the row's baseline, or a previous sync already blocked
    // it. Records the conflict the first time it is seen.
    internal fun isManualEditConflicted(
        uid: String,
        day: DailyCountEntity,
        cloudCount: Long,
        // Round 3 Area A P3: inside a Firestore transaction / before a
        // batch commit the check must be side-effect free — the tx
        // lambda can retry or abort, and recording there queued a
        // conflict message (and a prefs block) for a sync that never
        // landed. Callers there pass record=false, collect the
        // conflicts, and record them after the commit succeeds.
        record: Boolean = true,
        collectStaleClears: MutableList<String>? = null
    ): Boolean {
        // Round 5 Area A P2: cloud == local manual count means
        // the edit is already applied in the cloud — not a
        // conflict. Clear any stale block (see counter twin).
        if (cloudCount == day.count) {
            if (collectStaleClears != null) {
                collectStaleClears.add(day.dateKey)
            } else {
                clearManualEditConflict(uid, day.dateKey)
            }
            return false
        }
        val blockedDayCloudCount =
            getBlockedManualEditCloudCount(uid, day.dateKey)
        if (blockedDayCloudCount != null) {
            // Round 2 Area A P2-4: a prefs block may have been recorded
            // by a background instance whose in-memory list never
            // reached the UI. Record it here too (record... dedupes
            // and skips counts already surfaced), and refresh the
            // blocked cloud count so a re-edit re-bases to the latest.
            // Cluster A fix (counter twin): cloud back AT the
            // baseline is not a new move — keep the recorded
            // blocked count instead of overwriting it with the
            // baseline (re-base would over-push the difference).
            if (record) {
                val effectiveCloudCount =
                    if (cloudCount == day.lastSyncedCount) {
                        blockedDayCloudCount
                    } else {
                        cloudCount
                    }
                recordManualEditConflict(
                    uid, day.dateKey, day.count, effectiveCloudCount
                )
            }
            return true
        }
        // Migration: no baseline, nothing to compare against — allow it.
        if (day.lastSyncedCount < 0L) return false
        if (cloudCount == day.lastSyncedCount) return false
        if (record) recordManualEditConflict(uid, day.dateKey, day.count, cloudCount)
        return true
    }

    internal fun recordManualEditConflicts(conflicts: Collection<ManualEditConflict>) {
        for (conflict in conflicts) {
            recordManualEditConflict(
                conflict.userId, conflict.dateKey, conflict.localCount,
                conflict.cloudCount, conflict.label
            )
        }
    }

    // Fix 118 (Round 6 S6-P3-10) + Fix 120 (Round 7 S-P2-1): DELIBERATE
    // — a manual day edit always wins over other phones' counts. The edit
    // is an absolute correction (e.g. fixing a wrongly-high count), not a
    // delta, so it is written with the local count only and no base check.
    // The write also stamps manualEditAtMillis (the edit's client time)
    // on the cloud doc: the other phone's merge adopts the correction
    // when it is newer than its own row (see resolveDailyCountConflict).
    // Without that flag maxOf would re-push the higher count and the
    // reduction would ping-pong and die — the old comment's "transient"
    // claim was wrong. Taking maxOf here instead would break deliberate
    // reductions (fix 101).
    private suspend fun pushManualDaysToCloudBatch(
        uid: String,
        days: List<DailyCountEntity>,
        collectionPath: String,
        syncWarnings: MutableList<String> = mutableListOf()
        // Returns the dateKeys whose write was rejected as conflicted
        // (or isolated as rules-denied, Round 45 F1), so callers never
        // mark them synced — the edit stays pending until the user
        // re-edits that day / the denial is repaired.
    ): List<String> {
        if (days.isEmpty()) return emptyList()
        val conflicted = mutableListOf<String>()
        // Round 5 Area A P1: this was a WriteBatch whose conflict
        // check ran against the cloud snapshot fetched at the
        // START of the sync. Another device moving the same day
        // between that fetch and the batch commit was silently
        // overwritten by the absolute manual set — the exact
        // overwrite Fix 162 exists to prevent. Now one Firestore
        // TRANSACTION per chunk: every doc is read INSIDE the
        // transaction and the conflict check runs on that fresh
        // read, so a concurrent cloud move either lands before
        // the read (conflict, rejected) or forces the transaction
        // to retry against the new value. Chunked at 100 docs,
        // like the pending-days transaction.
        for (rawChunk in days.chunked(100)) {
            // Round 45 Area A F1: push the healed row
            // (persisted), never raw corrupt fields.
            val chunk = rawChunk.map { healDayRowForPush(it) }
            // Conflicts recorded only after the transaction
            // commits (the lambda may retry/abort).
            val txConflicts = mutableListOf<ManualEditConflict>()
            val txStaleClears = mutableListOf<String>()
            var tombstoned = false
            try {
                firestore.runTransaction { tx ->
                    txConflicts.clear()
                    txStaleClears.clear()
                    // Round 9 Area A P1: profile read inside
                    // the tx — a tombstone landing mid-push
                    // retries the tx and blocks every write.
                    tombstoned = isTombstoneSnap(
                        tx.get(firestore.collection("users").document(uid))
                    )
                    if (tombstoned) return@runTransaction null
                    // Firestore transactions require all reads
                    // before any write.
                    val snaps = chunk.map { day ->
                        val docRef = firestore.collection("users").document(uid)
                            .collection("daily_counts").document(day.dateKey)
                        day to (docRef to tx.get(docRef))
                    }
                    for ((day, refAndSnap) in snaps) {
                        val (docRef, snap) = refAndSnap
                        if (snap.exists()) {
                            val cloudCount = (snap.getLong("count") ?: 0L)
                                .coerceIn(0L, MAX_COUNT)
                            if (isManualEditConflicted(
                                    uid, day, cloudCount, record = false,
                                    collectStaleClears = txStaleClears
                                )
                            ) {
                                txConflicts.add(
                                    ManualEditConflict(day.dateKey, day.count, cloudCount, uid)
                                )
                                continue
                            }
                            val pushStamp =
                                pushClientStamp(day.updatedAtMillis)
                            val updatePayload = mutableMapOf<String, Any>(
                                "count" to day.count
                                    .coerceIn(0L, MAX_COUNT),
                                "clientUpdatedAt" to pushStamp,
                                "manualEditAtMillis" to pushStamp,
                                "updatedAt" to FieldValue.serverTimestamp()
                            )
                            // Round 6 Area A P2: target uploads only
                            // when metadata-pending (or the cloud
                            // has none) — a count-only manual edit
                            // must not revert a newer cloud target
                            // with this phone's stale stamp.
                            // Round 45 Area A F1: an INVALID
                            // cloud target (over 10M / wrong
                            // shape) is repaired too — leaving
                            // it in place rejected the whole
                            // transaction under the rules.
                            val cloudTargetRaw =
                                snap.get("dailyTarget")
                            val cloudTargetValid =
                                (cloudTargetRaw as? Long)
                                    ?.let { it in 1L..10_000_000L } == true
                            if (day.metadataPendingSync ||
                                !cloudTargetValid
                            ) {
                                val healedTarget =
                                    day.dailyTarget
                                        .coerceIn(0, 10_000_000)
                                if (healedTarget > 0) {
                                    updatePayload["dailyTarget"] =
                                        healedTarget
                                } else if (
                                    cloudTargetRaw != null &&
                                    !cloudTargetValid
                                ) {
                                    updatePayload["dailyTarget"] =
                                        FieldValue.delete()
                                }
                            }
                            // Round 46 Area A F1: whole-doc
                            // repair rides (deltaPushIds,
                            // userId/dateKey, createdAt) —
                            // fields this branch does not
                            // write denied it whole-doc.
                            tx.update(
                                docRef,
                                withCloudRepair(
                                    updatePayload,
                                    cloudDayRepairFields(
                                        snap.data, uid,
                                        day.dateKey,
                                        existingDeltaDeviceKey()
                                    )
                                )
                            )
                        } else {
                            val pushStamp =
                                pushClientStamp(day.updatedAtMillis)
                            val createPayload = mutableMapOf<String, Any>(
                                "userId" to uid,
                                "dateKey" to day.dateKey,
                                "count" to day.count
                                    .coerceIn(0L, MAX_COUNT),
                                "clientUpdatedAt" to pushStamp,
                                "manualEditAtMillis" to pushStamp,
                                "createdAt" to FieldValue.serverTimestamp(),
                                "updatedAt" to FieldValue.serverTimestamp()
                            )
                            // R4-C9: a new cloud day carries the target recorded on the device.
                            val healedTarget = day.dailyTarget
                                .coerceIn(0, 10_000_000)
                            if (healedTarget > 0) {
                                createPayload["dailyTarget"] =
                                    healedTarget
                            }
                            tx.set(docRef, createPayload)
                        }
                    }
                    null
                }.awaitSyncWrite("manual days push")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handleFirestoreError(e, OperationType.WRITE, collectionPath, auth)
                // Round 45 Area A F1: a rules-denied
                // chunk retries per row so one corrupt
                // row cannot block the other 99; a
                // single denied row stays pending with
                // an honest warning. Transient failures
                // still abort for retry.
                if (!isIsolatablePushFailure(e)) throw e
                if (chunk.size > 1) {
                    for (day in chunk) {
                        conflicted.addAll(
                            pushManualDaysToCloudBatch(
                                uid, listOf(day),
                                collectionPath, syncWarnings
                            )
                        )
                    }
                } else {
                    val day = chunk.first()
                    conflicted.add(day.dateKey)
                    syncWarnings.add(
                        "The day record for " +
                            capErrorDetailText(day.dateKey, 40) +
                            " could not be uploaded — the " +
                            "server refused it, so it stays " +
                            "pending on this phone. Please " +
                            "contact support if this keeps " +
                            "happening."
                    )
                }
                continue
            }
            if (tombstoned) throw deletedAccountException()
            recordManualEditConflicts(txConflicts)
            txStaleClears.forEach { clearManualEditConflict(uid, it) }
            conflicted.addAll(txConflicts.map { it.dateKey })
            // Round 17 Area A P1: a landed manual absolute
            // set supersedes any pending delta record for
            // the day; conflicted days keep theirs.
            val conflictedKeys = txConflicts.map { it.dateKey }.toSet()
            for (day in chunk) {
                if (day.dateKey !in conflictedKeys) {
                    clearPendingDeltaPush(
                        uid, DELTA_KIND_DAY, day.dateKey
                    )
                }
            }
        }
        return conflicted
    }

    /**
     * Fix 115 (Round 6 S6-P2-2): push pending days in ONE transaction per
     * chunk instead of one transaction per day. A long offline stretch
     * needed a round trip per pending day, so every run reported "timed
     * out" while converging.
     * Fix 144 (Round 9 L3-P1-1): the transaction pushes DELTAS, not
     * maxOf — each non-manual day sends only (local - lastSyncedCount)
     * via FieldValue.increment, so two phones counting on one account
     * stop overwriting each other's taps. The baseline is lastSyncedCount,
     * or the current cloud count on first run (migration: -1), so nothing
     * double-counts. Manual edits keep the absolute-set semantics.
     * Chunked at 100 days, well under the 500-doc transaction limit. The
     * local days are re-read BEFORE the transaction (the transaction
     * lambda cannot suspend); the post-write reconciliation below is the
     * same per-day logic as before.
     */
    // Round 4 Area A P2: pre-push day snapshot (count, updatedAt,
    // baseline, dailyTarget) for post-push reconciliation.
    private data class DayPushSnapshot(
        val first: Long,
        val second: Long,
        val third: Long,
        val fourth: Int
    )

    private suspend fun pushPendingDaysRaceSafeBatch(
        uid: String,
        pendingDays: List<DailyCountEntity>,
        collectionPath: String,
        syncWarnings: MutableList<String> = mutableListOf()
    ) {
        if (pendingDays.isEmpty()) return
        for (chunk in pendingDays.chunked(100)) {
            // Round 45 Area A F1: re-read AND heal
            // persisted before the snapshot/claim —
            // a local-only pending row bypasses the
            // merge loop and pushed raw corrupt
            // count/target/stamp into a rules
            // rejection that wedged the whole chunk
            // and every counter behind it.
            val days = chunk.map { healDayRowForPush(it) }
            // Fix 120 (Round 7 S-P2-3): the pre-transaction snapshot — the
            // reconciliation below only clears rows unchanged since this
            // read, so an edit landing mid-push is never cleared unpushed.
            // Round 4 Area A P2: snapshot carries dailyTarget too, so a
            // mid-push target edit keeps the row pending after rebase.
            val snapshotByKey = days.associate {
                it.dateKey to DayPushSnapshot(it.count, it.updatedAtMillis, it.lastSyncedCount, it.dailyTarget)
            }
            // Round 19 Area A P3-3: which snapshots were
            // manual absolute sets (their finalCount is a
            // value we wrote — see reconcile below).
            val manualSnapshotKeys = days
                .filter { it.isManualEdit }
                .map { it.dateKey }.toSet()
            // Round 3 Area A P3: conflicts found inside the tx are
            // collected and recorded only after it commits — the tx
            // lambda may retry/abort, and recording inside it queued
            // messages for a sync that never landed.
            val txConflicts = mutableListOf<ManualEditConflict>()
            val txStaleClears = mutableListOf<String>()
            // Round 17 Area A P1: pending delta-push records
            // claimed (committed) BEFORE the transaction, and
            // the days whose stamp the transaction found
            // already landed (retry of a landing-unknown
            // write — no second increment).
            val deviceKey = deltaDeviceKey()
            val pendingPushByKey = days.filter { day ->
                !day.isManualEdit &&
                    (day.lastSyncedCount < 0L ||
                        day.count > day.lastSyncedCount)
            }.associate { day ->
                day.dateKey to claimPendingDeltaPush(
                    uid, DELTA_KIND_DAY, day.dateKey,
                    snapshotCount = day.count,
                    snapshotUpdatedAtMillis = day.updatedAtMillis,
                    baseline = day.lastSyncedCount
                )
            }
            val landedAlreadyKeys = mutableSetOf<String>()
            var tombstoned = false
            val finalCounts = try {
                firestore.runTransaction { tx ->
                    txConflicts.clear()
                    txStaleClears.clear()
                    landedAlreadyKeys.clear()
                    // Round 9 Area A P1: tombstone read inside
                    // the tx (see pushManualDaysToCloudBatch).
                    tombstoned = isTombstoneSnap(
                        tx.get(firestore.collection("users").document(uid))
                    )
                    if (tombstoned) return@runTransaction emptyMap<String, Long>()
                    val results = mutableMapOf<String, Long>()
                    // Round 6 Area A P3: all reads before any
                    // write — this loop interleaved tx.get with
                    // tx.update per day, which Firestore
                    // transactions reject (reads-after-writes).
                    val snaps = days.map { day ->
                        val docRef = firestore.collection("users").document(uid)
                            .collection("daily_counts").document(day.dateKey)
                        Triple(day, docRef, tx.get(docRef))
                    }
                    for ((day, docRef, snap) in snaps) {
                        if (snap.exists()) {
                            val cloudCount = (snap.getLong("count") ?: 0L).coerceIn(0L, MAX_COUNT)
                            if (day.isManualEdit) {
                                // Fix 162 (Round 10 L3-P3-2): same guard
                                // as the batch path, against the freshest
                                // cloud count (this transaction's own
                                // read). A conflicted day is skipped, not
                                // written, and left out of `results` so the
                                // reconciliation below leaves it pending
                                // until the user re-edits it.
                                if (isManualEditConflicted(
                                        uid, day, cloudCount, record = false,
                                        collectStaleClears = txStaleClears
                                    )
                                ) {
                                    txConflicts.add(
                                        ManualEditConflict(day.dateKey, day.count, cloudCount, uid)
                                    )
                                    continue
                                }
                                // Manual edits keep the absolute-set
                                // semantics (Fix 118/120) — a correction is
                                // authoritative, not a delta. The write is
                                // unconditional: it stamps the correction
                                // flag even when the count is unchanged, so
                                // the other phone adopts it.
                                val targetCount = day.count
                                    .coerceIn(0L, MAX_COUNT)
                                val pushStamp =
                                    pushClientStamp(day.updatedAtMillis)
                                val updatePayload = mutableMapOf<String, Any>(
                                    "count" to targetCount,
                                    "clientUpdatedAt" to pushStamp,
                                    "updatedAt" to FieldValue.serverTimestamp()
                                )
                                updatePayload["manualEditAtMillis"] = pushStamp
                                // Target repair: metadata-
                                // pending or invalid cloud
                                // target (see manual batch).
                                val cloudTargetRaw =
                                    snap.get("dailyTarget")
                                val cloudTargetValid =
                                    (cloudTargetRaw as? Long)
                                        ?.let { it in 1L..10_000_000L } == true
                                if (day.metadataPendingSync ||
                                    !cloudTargetValid
                                ) {
                                    val healedTarget =
                                        day.dailyTarget
                                            .coerceIn(0, 10_000_000)
                                    if (healedTarget > 0) {
                                        updatePayload["dailyTarget"] =
                                            healedTarget
                                    } else if (
                                        cloudTargetRaw != null &&
                                        !cloudTargetValid
                                    ) {
                                        updatePayload["dailyTarget"] =
                                            FieldValue.delete()
                                    }
                                }
                                // Round 46 Area A F1:
                                // whole-doc repair rides
                                // (manual batch twin).
                                tx.update(
                                    docRef,
                                    withCloudRepair(
                                        updatePayload,
                                        cloudDayRepairFields(
                                            snap.data, uid,
                                            day.dateKey,
                                            deviceKey
                                        )
                                    )
                                )
                                results[day.dateKey] = targetCount
                            } else if (pendingPushByKey[day.dateKey]?.let { pending ->
                                    deltaStampAlreadyLanded(
                                        parseDeltaStamps(
                                            snap.get("deltaPushIds"),
                                            deviceKey
                                        ),
                                        deviceKey, pending.pushId
                                    )
                                } == true
                            ) {
                                // Round 17 Area A P1: this delta
                                // already landed (an earlier
                                // write timed out landing-
                                // unknown). No second increment;
                                // metadata still rides if pending,
                                // and reconciliation rebases from
                                // the record's original snapshot.
                                landedAlreadyKeys.add(day.dateKey)
                                val healedTarget =
                                    day.dailyTarget
                                        .coerceIn(0, 10_000_000)
                                val cloudTargetRaw =
                                    snap.get("dailyTarget")
                                val cloudTargetValid =
                                    (cloudTargetRaw as? Long)
                                        ?.let { it in 1L..10_000_000L } == true
                                val metadataPayload =
                                    if ((day.metadataPendingSync &&
                                            healedTarget > 0 &&
                                            healedTarget.toLong() !=
                                                (cloudTargetRaw as? Long
                                                    ?: 0L)) ||
                                        (cloudTargetRaw != null &&
                                            !cloudTargetValid)
                                    ) {
                                        mapOf<String, Any>(
                                            "dailyTarget" to
                                                if (healedTarget > 0) {
                                                    healedTarget
                                                } else {
                                                    FieldValue.delete()
                                                },
                                            "clientUpdatedAt" to
                                                pushClientStamp(
                                                    day.updatedAtMillis
                                                ),
                                            "updatedAt" to FieldValue.serverTimestamp()
                                        )
                                    } else {
                                        emptyMap()
                                    }
                                // Round 46 Area A F1: repair
                                // rides the metadata write,
                                // or lands alone when the
                                // branch writes nothing — a
                                // damaged manualEdit/delta/
                                // identity field otherwise
                                // denied every later push.
                                val repair =
                                    cloudDayRepairFields(
                                        snap.data, uid,
                                        day.dateKey, deviceKey
                                    )
                                if (metadataPayload.isNotEmpty() ||
                                    repair.isNotEmpty()
                                ) {
                                    tx.update(
                                        docRef,
                                        withCloudRepair(
                                            metadataPayload,
                                            repair
                                        )
                                    )
                                }
                                results[day.dateKey] = cloudCount
                            } else {
                                // Fix 144 (Round 9 L3-P1-1): delta sync.
                                // The baseline is lastSyncedCount, or the
                                // current cloud count on first run
                                // (migration: -1). A non-positive delta
                                // means nothing new to send — maxOf stays
                                // only as the guard that a delta is never
                                // negative.
                                val baseline = if (day.lastSyncedCount >= 0L) {
                                    day.lastSyncedCount
                                        .coerceIn(0L, MAX_COUNT)
                                } else {
                                    cloudCount
                                }
                                val delta = saturatingDelta(
                                    day.count.coerceIn(0L, MAX_COUNT),
                                    baseline
                                )
                                if (delta > 0L) {
                                    // Round 12 Area A P3-5: cap
                                    // the final write — an
                                    // increment past MAX_COUNT
                                    // is rejected by the rules
                                    // and wedged the whole batch.
                                    // Within cap: increment as
                                    // before. At/over cap: write
                                    // the capped absolute value.
                                    // Round 46 Area A F1: an
                                    // increment on a corrupt
                                    // raw count lands on the
                                    // raw value, not the
                                    // clamped count readers
                                    // judged — write the
                                    // capped absolute instead.
                                    val countWrite: Any =
                                        if (!cloudCountNeedsRepair(
                                                snap.get("count")
                                            ) &&
                                            deltaPushWithinCap(cloudCount, delta)
                                        ) {
                                            FieldValue.increment(delta)
                                        } else {
                                            cappedDeltaFinalCount(
                                                cloudCount, delta
                                            )
                                        }
                                    val updatePayload = mutableMapOf<String, Any>(
                                        "count" to countWrite,
                                        "clientUpdatedAt" to
                                            pushClientStamp(
                                                day.updatedAtMillis
                                            ),
                                        "updatedAt" to FieldValue.serverTimestamp()
                                    )
                                    // Round 17 Area A P1: stamp
                                    // rides in the same update as
                                    // the increment (atomic).
                                    pendingPushByKey[day.dateKey]?.let { pending ->
                                        updatePayload["deltaPushIds"] =
                                            mergedDeltaStamps(
                                                parseDeltaStamps(
                                                    snap.get("deltaPushIds"),
                                                    deviceKey
                                                ),
                                                deviceKey, pending.pushId
                                            )
                                    }
                                    // Round 6 Area A P2: metadata
                                    // rides only when pending —
                                    // or when the cloud target is
                                    // invalid and would reject
                                    // this whole update (F1).
                                    val healedTarget =
                                        day.dailyTarget
                                            .coerceIn(0, 10_000_000)
                                    val cloudTargetRaw =
                                        snap.get("dailyTarget")
                                    val cloudTargetValid =
                                        (cloudTargetRaw as? Long)
                                            ?.let {
                                                it in 1L..10_000_000L
                                            } == true
                                    if (day.metadataPendingSync ||
                                        !cloudTargetValid
                                    ) {
                                        if (healedTarget > 0) {
                                            updatePayload["dailyTarget"] =
                                                healedTarget
                                        } else if (
                                            cloudTargetRaw != null &&
                                            !cloudTargetValid
                                        ) {
                                            updatePayload["dailyTarget"] =
                                                FieldValue.delete()
                                        }
                                    }
                                    // Round 46 Area A F1:
                                    // repair rides the delta
                                    // (manualEditAtMillis -5
                                    // denied this branch,
                                    // which never writes it).
                                    tx.update(
                                        docRef,
                                        withCloudRepair(
                                            updatePayload,
                                            cloudDayRepairFields(
                                                snap.data, uid,
                                                day.dateKey,
                                                deviceKey
                                            )
                                        )
                                    )
                                    results[day.dateKey] =
                                        cappedDeltaFinalCount(cloudCount, delta)
                                } else {
                                    // Round 3 Area A P1-1: delta 0 must
                                    // still push metadata — a day whose
                                    // only change was its dailyTarget
                                    // was marked synced without the
                                    // target ever reaching the cloud,
                                    // and the next pull reverted it.
                                    // Round 6 Area A P2: only when
                                    // metadata is actually pending —
                                    // the unconditional write reverted
                                    // a newer cloud target.
                                    val healedTarget =
                                        day.dailyTarget
                                            .coerceIn(0, 10_000_000)
                                    val cloudTargetRaw =
                                        snap.get("dailyTarget")
                                    val cloudTargetValid =
                                        (cloudTargetRaw as? Long)
                                            ?.let {
                                                it in 1L..10_000_000L
                                            } == true
                                    val metadataPayload =
                                        if ((day.metadataPendingSync &&
                                                healedTarget > 0 &&
                                                healedTarget.toLong() !=
                                                    (cloudTargetRaw as? Long
                                                        ?: 0L)) ||
                                            (cloudTargetRaw != null &&
                                                !cloudTargetValid)
                                        ) {
                                            mapOf<String, Any>(
                                                "dailyTarget" to
                                                    if (healedTarget > 0) {
                                                        healedTarget
                                                    } else {
                                                        FieldValue.delete()
                                                    },
                                                "clientUpdatedAt" to
                                                    pushClientStamp(
                                                        day.updatedAtMillis
                                                    ),
                                                "updatedAt" to FieldValue.serverTimestamp()
                                            )
                                        } else {
                                            emptyMap()
                                        }
                                    // Round 46 Area A F1:
                                    // repair rides / lands
                                    // alone (landed-already
                                    // twin above).
                                    val repair =
                                        cloudDayRepairFields(
                                            snap.data, uid,
                                            day.dateKey,
                                            deviceKey
                                        )
                                    if (metadataPayload.isNotEmpty() ||
                                        repair.isNotEmpty()
                                    ) {
                                        tx.update(
                                            docRef,
                                            withCloudRepair(
                                                metadataPayload,
                                                repair
                                            )
                                        )
                                    }
                                    results[day.dateKey] = cloudCount
                                }
                            }
                        } else {
                            val pushStamp =
                                pushClientStamp(day.updatedAtMillis)
                            val createPayload = mutableMapOf<String, Any>(
                                "userId" to uid,
                                "dateKey" to day.dateKey,
                                "count" to day.count
                                    .coerceIn(0L, MAX_COUNT),
                                "clientUpdatedAt" to pushStamp,
                                "createdAt" to FieldValue.serverTimestamp(),
                                "updatedAt" to FieldValue.serverTimestamp()
                            )
                            // Fix 120 (Round 7 S-P2-1): same flag as above.
                            if (day.isManualEdit) createPayload["manualEditAtMillis"] = pushStamp
                            // Round 17 Area A P1: stamp the
                            // create too — a landing-unknown
                            // create retry then recognises the
                            // doc as its own instead of
                            // delta-pushing the full count
                            // into it.
                            pendingPushByKey[day.dateKey]?.let { pending ->
                                createPayload["deltaPushIds"] = mapOf(
                                    deviceKey to pending.pushId
                                )
                            }
                            // R4-C9: a new cloud day carries the target recorded on the device.
                            val healedTarget = day.dailyTarget
                                .coerceIn(0, 10_000_000)
                            if (healedTarget > 0) {
                                createPayload["dailyTarget"] =
                                    healedTarget
                            }
                            tx.set(docRef, createPayload)
                            results[day.dateKey] = day.count
                                .coerceIn(0L, MAX_COUNT)
                        }
                    }
                    results
                }.awaitSyncWrite("pending days push")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                handleFirestoreError(e, OperationType.UPDATE, collectionPath, auth)
                // Round 45 Area A F1: per-row isolation
                // (see manual batch) — a denied chunk
                // retries singly, a single denied row
                // stays pending with an honest warning
                // and counters behind it still sync.
                if (!isIsolatablePushFailure(e)) throw e
                if (days.size > 1) {
                    for (day in days) {
                        pushPendingDaysRaceSafeBatch(
                            uid, listOf(day),
                            collectionPath, syncWarnings
                        )
                    }
                } else {
                    val day = days.first()
                    syncWarnings.add(
                        "The day record for " +
                            capErrorDetailText(day.dateKey, 40) +
                            " could not be uploaded — the " +
                            "server refused it, so it stays " +
                            "pending on this phone. Please " +
                            "contact support if this keeps " +
                            "happening."
                    )
                }
                continue
            }
            if (tombstoned) throw deletedAccountException()

            recordManualEditConflicts(txConflicts)
            txStaleClears.forEach { clearManualEditConflict(uid, it) }
            // Fix 185 (Lane B audit, 1 Dec): the reconciliation below runs
            // in NonCancellable. The 10 s sync timeout (withTimeoutOrNull
            // in syncWithCloud) can fire between the transaction commit
            // above and the baseline writes here — the commit already
            // landed, but the baseline never moved, so the next sync
            // re-sent the same delta and DOUBLE-counted those taps.
            // Cancellation mid-transaction is safe (the commit either
            // happened or not, and the row stays pending either way);
            // cancellation after the commit returns is the hole, and
            // these few Room writes must complete. Process death in the
            // same window (milliseconds per day) still leaves the
            // baseline stale — that residual is unavoidable without a
            // two-system journal, and is bounded to one delta re-send.
            // Round 17 Area A P1: a day whose delta was
            // found already landed reconciles from the
            // pending record's ORIGINAL snapshot — taps
            // since that snapshot are the still-pending
            // remainder (rebase keeps them), not part of
            // the landed delta. The current snapshot would
            // rebase them away.
            val reconcileSnapshotByKey = snapshotByKey.mapValues {
                (dateKey, snap) ->
                val pending = pendingPushByKey[dateKey]
                if (dateKey in landedAlreadyKeys && pending != null) {
                    DayPushSnapshot(
                        pending.snapshotCount,
                        pending.snapshotUpdatedAtMillis,
                        pending.baseline,
                        snap.fourth
                    )
                } else {
                    snap
                }
            }
            val finalCountsSnapshot = finalCounts
            withContext(NonCancellable) {
            // Round 19 Area A P3-3: a pending record is
            // cleared only for a day whose landed cloud
            // value reconcile actually accounted (rebase /
            // baseline advance / compare-and-clear). A
            // no-op reconcile (row manual-edited mid-push)
            // used to clear anyway with the baseline stale,
            // and the manual conflict check then read our
            // own landed delta as a cloud move.
            val accountedKeys = mutableSetOf<String>()
            for ((dateKey, finalCount) in finalCountsSnapshot) {
                val localAfter = dailyDao.getDay(uid, dateKey)
                if (localAfter == null) {
                    accountedKeys.add(dateKey)
                    continue
                }
                // Round 17 Area A P1: a claimed delta day
                // (applied now, or found already landed)
                // always rebases: count = final + taps since
                // the snapshot, baseline = final. The branch
                // guards below skipped reconciliation when
                // the cloud overtook the local row mid-push
                // (another phone pushed past it) while taps
                // had also landed locally — baseline stayed
                // stale, the record cleared, and the next
                // sync re-sent the landed delta. Rebase is
                // exact in every ordering; manual rows keep
                // their own path.
                val claimedPush = pendingPushByKey[dateKey]
                if (claimedPush != null && !localAfter.isManualEdit) {
                    val snap = reconcileSnapshotByKey[dateKey]
                    val rebasedRows = dailyDao.rebaseDayAfterPush(
                        uid, dateKey,
                        snapshotCount = snap?.first
                            ?: claimedPush.snapshotCount,
                        finalCount = finalCount.coerceIn(0L, MAX_COUNT),
                        snapshotUpdatedAtMillis = snap?.second
                            ?: claimedPush.snapshotUpdatedAtMillis,
                        snapshotDailyTarget = snap?.fourth ?: -1
                    )
                    if (rebasedRows > 0) {
                        accountedKeys.add(dateKey)
                    } else {
                        // P3-3: a manual edit landed between
                        // the read and the rebase (its
                        // isManualEdit = 0 guard no-oped).
                        // Account the landed delta as the
                        // baseline, manual row preserved.
                        val fresh = dailyDao.getDay(uid, dateKey)
                        // Round 21 Area A P3-5: a claimed
                        // day whose row was deleted between
                        // the read and the rebase accounts
                        // like the counter twin (fresh ==
                        // null returns accounted there) —
                        // the old day branch never added
                        // it, so the pending record stood
                        // forever for a row that no longer
                        // exists and could be resurrected
                        // against a recreated day.
                        if (fresh == null) {
                            accountedKeys.add(dateKey)
                        } else if (
                            manualEditReconcileAdvancesBaseline(
                                claimedDelta = true,
                                snapshotWasManual =
                                    dateKey in manualSnapshotKeys,
                                localIsManual = fresh.isManualEdit,
                                rowChangedSinceSnapshot = true
                            )
                        ) {
                            dailyDao.updateLastSyncedCount(
                                uid, dateKey,
                                finalCount.coerceIn(0L, MAX_COUNT)
                            )
                            accountedKeys.add(dateKey)
                        }
                    }
                    continue
                }
                if (localAfter.count > finalCount && !localAfter.isManualEdit) {
                    // Fix 144 (Round 9 L3-P1-1): still pending, but the
                    // push landed — record the cloud count as the new
                    // baseline so the next push sends only the remainder
                    // (taps that landed mid-push), not the pushed part
                    // again.
                    // Round 1 Area A (manual-correction resurrection):
                    // local > final is NOT always mid-push taps. When a
                    // manual correction on another phone lowered the
                    // cloud after this row's baseline was taken, the gap
                    // is the corrected-away count; keeping the local
                    // count and only moving the baseline made the next
                    // push re-send that gap as a fresh delta, undoing
                    // the correction. Rebase the count itself to the
                    // pushed cloud value plus only the taps that landed
                    // after the pre-push snapshot.
                    val snap = reconcileSnapshotByKey[dateKey]
                    val snapCount = snap?.first
                    // Round 3 Area A P1-1/P1-2: no delta was pushed
                    // (snapshot at/below its baseline) and the cloud
                    // sits below the local count — e.g. a restored
                    // count the cloud never received. Rebasing would
                    // lower the local count to the cloud value and
                    // lose it. Keep the local count pending and move
                    // only the baseline to the cloud count, so the
                    // next sync uploads exactly the difference.
                    if (snap != null && snap.third >= 0L && snapCount != null &&
                        snapCount <= snap.third && finalCount < snapCount
                    ) {
                        dailyDao.updateLastSyncedCount(uid, dateKey, finalCount)
                        accountedKeys.add(dateKey)
                    } else if (snapCount == null) {
                        dailyDao.updateLastSyncedCount(uid, dateKey, finalCount)
                        accountedKeys.add(dateKey)
                    } else {
                        // Round 20 Area A P3-1: honour the
                        // rebase row count. A manual edit
                        // landing between the localAfter
                        // read and this rebase trips its
                        // isManualEdit = 0 guard (0 rows) —
                        // the old code marked the day
                        // accounted anyway, cleared the
                        // pending record, and left the
                        // baseline stale, so the manual
                        // conflict check read our own
                        // landed value as a cloud move.
                        // Account only when the rebase
                        // landed, or the baseline already
                        // holds the landed value; otherwise
                        // advance the baseline like the
                        // manual branch below, or keep the
                        // record for the retry.
                        val rebasedRows = dailyDao.rebaseDayAfterPush(
                            uid, dateKey, snapCount, finalCount,
                            snapshotUpdatedAtMillis = snap?.second ?: -1L,
                            snapshotDailyTarget = snap?.fourth ?: -1
                        )
                        if (rebasedRows > 0) {
                            accountedKeys.add(dateKey)
                        } else {
                            val fresh = dailyDao.getDay(uid, dateKey)
                            when {
                                fresh == null ||
                                    reconcileAccountedAfterRebase(
                                        rebasedRows,
                                        fresh.lastSyncedCount,
                                        finalCount.coerceIn(
                                            0L, MAX_COUNT
                                        )
                                    ) ->
                                    accountedKeys.add(dateKey)
                                manualEditReconcileAdvancesBaseline(
                                    claimedDelta =
                                        claimedPush != null,
                                    snapshotWasManual =
                                        dateKey in manualSnapshotKeys,
                                    localIsManual =
                                        fresh.isManualEdit,
                                    rowChangedSinceSnapshot = true
                                ) -> {
                                    dailyDao.updateLastSyncedCount(
                                        uid, dateKey,
                                        finalCount.coerceIn(0L, MAX_COUNT)
                                    )
                                    accountedKeys.add(dateKey)
                                }
                                // else: not accounted — the
                                // pending record stands for
                                // the retry.
                            }
                        }
                    }
                    continue
                }
                if (finalCount > localAfter.count && !localAfter.isManualEdit) {
                    // Fix 135 (Round 9 B2): same snapshot check as the else
                    // branch below — a manual reduction landing between the
                    // re-read above and this upsert must not be overwritten
                    // with the stale finalCount. A changed row stays pending
                    // for its own manual push (taps are subsumed by maxOf,
                    // but a changed row is still safe to leave pending).
                    val snap = reconcileSnapshotByKey[dateKey]
                    var adoptedRows = 0
                    if (snap != null && localAfter.count == snap.first && localAfter.updatedAtMillis == snap.second) {
                        // Round 2 Area A P3-10: atomic compare-and-adopt.
                        adoptedRows =
                            dailyDao.adoptCloudDayCountIfUnchanged(
                                uid, dateKey, snap.first, snap.second,
                                finalCount.coerceIn(0L, MAX_COUNT), System.currentTimeMillis(),
                                dailyTarget = snap.fourth
                            )
                    }
                    if (adoptedRows > 0) {
                        accountedKeys.add(dateKey)
                    } else {
                        // Round 21 Area A P3-5: changed-row
                        // twin of the else branch below —
                        // a manual edit landing after the
                        // localAfter read (snapshot mismatch
                        // or a 0-row adopt) advances ONLY
                        // the baseline to the landed value
                        // and accounts, instead of leaving
                        // the baseline stale for the manual
                        // conflict check to read our own
                        // landed value as a cloud move. A
                        // deleted row accounts; a baseline
                        // already at the landed value too.
                        val fresh = dailyDao.getDay(uid, dateKey)
                        when {
                            fresh == null ||
                                reconcileAccountedAfterRebase(
                                    adoptedRows,
                                    fresh.lastSyncedCount,
                                    finalCount.coerceIn(
                                        0L, MAX_COUNT
                                    )
                                ) ->
                                accountedKeys.add(dateKey)
                            manualEditReconcileAdvancesBaseline(
                                claimedDelta =
                                    claimedPush != null,
                                snapshotWasManual =
                                    dateKey in manualSnapshotKeys,
                                localIsManual =
                                    fresh.isManualEdit,
                                rowChangedSinceSnapshot = true
                            ) -> {
                                dailyDao.updateLastSyncedCount(
                                    uid, dateKey,
                                    finalCount.coerceIn(
                                        0L, MAX_COUNT
                                    )
                                )
                                accountedKeys.add(dateKey)
                            }
                            // else: not accounted — the
                            // pending record stands.
                        }
                    }
                } else {
                    // Fix 120 (Round 7 S-P2-3): only clear if the row is
                    // unchanged since the pre-transaction snapshot — a
                    // manual reduction landing mid-push falls into this
                    // branch and must stay pending for its own push.
                    val snap = reconcileSnapshotByKey[dateKey]
                    var markedRows = 0
                    if (snap != null && localAfter.count == snap.first && localAfter.updatedAtMillis == snap.second) {
                        // Fix 144 (Round 9 L3-P1-1): a manual row's cloud
                        // value is the absolute pushed count; a normal
                        // row's is the post-push cloud count — either way
                        // the row is synced to finalCount.
                        // Round 2 Area A P3-10: atomic compare-and-clear.
                        markedRows =
                            dailyDao.markDaySyncedIfUnchangedAnyManual(
                                uid, dateKey, snap.first, snap.second,
                                finalCount.coerceIn(0L, MAX_COUNT),
                                dailyTarget = snap.fourth
                            )
                    }
                    if (markedRows > 0) {
                        accountedKeys.add(dateKey)
                    } else if (manualEditReconcileAdvancesBaseline(
                            claimedDelta = claimedPush != null,
                            snapshotWasManual =
                                dateKey in manualSnapshotKeys,
                            localIsManual = localAfter.isManualEdit,
                            // Unmarked here means the row is
                            // not the snapshot row (count /
                            // updatedAt / target moved).
                            rowChangedSinceSnapshot = true
                        )
                    ) {
                        // Round 19 Area A P3-3: manual edit
                        // landed mid-push — preserve the
                        // manual row (count, pending, flag)
                        // and advance ONLY the baseline to
                        // the value we landed, so the next
                        // manual check does not read our own
                        // delta / absolute set as a spurious
                        // cloud-moved conflict. Only then is
                        // the pending record spent.
                        dailyDao.updateLastSyncedCount(
                            uid, dateKey,
                            finalCount.coerceIn(0L, MAX_COUNT)
                        )
                        accountedKeys.add(dateKey)
                    }
                }
            }
            // Round 17 Area A P1 + Round 19 Area A P3-3:
            // clear the pending record only where reconcile
            // accounted the landed value (see accountedKeys).
            // Conflicted manual days are absent from
            // finalCounts and keep theirs until the edit
            // lands; a no-op reconcile keeps its record too,
            // so the retry still recognises the stamp.
            for (dateKey in accountedKeys) {
                clearPendingDeltaPush(uid, DELTA_KIND_DAY, dateKey)
            }
            } // Fix 185: end NonCancellable reconciliation
        }
    }

    /** Round 17 Area A P1: counter push result (see
     *  pushCustomCounterToCloud). */
    private data class CounterPushOutcome(
        val finalCount: Long?,
        val landedAlready: PendingDeltaPush? = null,
        // A delta record was claimed for this push (applied
        // or already landed): reconciliation must rebase,
        // never skip on a changed row (see day twin).
        val deltaClaimed: Boolean = false
    )

    /**
     * Fix 186 (Lane B audit, 1 Dec): custom counters push DELTAS, not
     * absolute counts — mirroring Fix 144 for daily counts. Two phones
     * counting the same custom zikr on one account used to lose taps:
     * the old code absolute-set currentCount and the merge took maxOf,
     * so the second phone's taps vanished. Now a normal push sends only
     * (currentCount - lastSyncedCount) via FieldValue.increment inside
     * one transaction that reads the fresh cloud count first — the
     * transaction's read is what makes the post-push count exact, so
     * the caller's reconciliation can re-baseline the row instead of
     * re-sending the delta. Manual edits keep the absolute-set
     * semantics (Fix 118/120). Returns the cloud count after the push
     * (the caller's new baseline); a delta <= 0 writes nothing and
     * returns the cloud count as read.
     */
    private suspend fun pushCustomCounterToCloud(
        uid: String,
        counter: CustomCounterEntity,
        collectionPath: String,
        // Fix 120 (Round 7 S-P2-1): a manual edit stamps the correction
        // flag (its client time) so the other phone's merge adopts it.
        // Normal pushes leave the flag untouched — it is the last manual
        // correction's time, not this push's time.
        isManualEdit: Boolean = false
        // Round 4 Area A P2: null finalCount = manual edit
        // rejected as conflicted (cloud moved since
        // baseline) — nothing was written; the row stays
        // pending+manual until re-edit. Round 17 Area A
        // P1: landedAlready carries the pending record
        // when the delta stamp was already in the cloud
        // (no second increment; reconcile from its
        // original snapshot).
    ): CounterPushOutcome {
        // Round 45 Area A F1: payload values healed/
        // clamped (callers also persist the heal
        // before the snapshot; this is the belt for
        // a row corrupted mid-sync). Legit values
        // pass byte-identically.
        val pushName = healedCounterName(counter.name)
        val pushTarget =
            counter.targetCount.coerceIn(1L, MAX_COUNT)
        val pushCurrent =
            counter.currentCount.coerceIn(0L, MAX_COUNT)
        val pushStamp = pushClientStamp(counter.updatedAtMillis)
        val docRef = firestore.collection("users").document(uid)
            .collection("custom_counters").document(counter.id)

        // Round 17 Area A P1: claim the pending record
        // (committed) before the transaction.
        val deviceKey = deltaDeviceKey()
        val pendingPush = if (!isManualEdit &&
            (counter.lastSyncedCount < 0L ||
                counter.currentCount > counter.lastSyncedCount)
        ) {
            claimPendingDeltaPush(
                uid, DELTA_KIND_COUNTER, counter.id,
                snapshotCount = pushCurrent,
                snapshotUpdatedAtMillis = counter.updatedAtMillis,
                baseline = if (counter.lastSyncedCount >= 0L) {
                    counter.lastSyncedCount
                        .coerceIn(0L, MAX_COUNT)
                } else {
                    -1L
                }
            )
        } else {
            null
        }
        var landedAlready: PendingDeltaPush? = null

        // Conflicts found inside the tx are recorded only after it
        // commits (tx lambda may retry/abort) — same as days.
        val txConflicts = mutableListOf<ManualEditConflict>()
        val txStaleClears = mutableListOf<String>()
        var tombstoned = false
        val result: Long? = try {
            firestore.runTransaction { tx ->
                txConflicts.clear()
                txStaleClears.clear()
                landedAlready = null
                // Round 9 Area A P1: tombstone read inside the
                // tx (see pushManualDaysToCloudBatch) — reads
                // before writes, so it precedes the counter get.
                tombstoned = isTombstoneSnap(
                    tx.get(firestore.collection("users").document(uid))
                )
                if (tombstoned) return@runTransaction null
                val snap = tx.get(docRef)
                if (!snap.exists()) {
                    val createPayload = mutableMapOf<String, Any>(
                        "userId" to uid,
                        "name" to pushName,
                        "targetCount" to pushTarget,
                        "currentCount" to pushCurrent,
                        "clientUpdatedAt" to pushStamp,
                        "createdAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                    if (isManualEdit) createPayload["manualEditAtMillis"] = pushStamp
                    // Round 17 Area A P1: stamp the create
                    // (see the day twin).
                    pendingPush?.let { pending ->
                        createPayload["deltaPushIds"] = mapOf(
                            deviceKey to pending.pushId
                        )
                    }
                    tx.set(docRef, createPayload)
                    pushCurrent
                } else {
                    val cloudCount = (snap.getLong("currentCount") ?: 0L).coerceIn(0L, MAX_COUNT)
                    // Round 45 Area A F1: invalid cloud
                    // name/target would reject any update
                    // that leaves them in place — repair
                    // rides even without metadata intent.
                    val cloudNameRaw = snap.get("name") as? String
                    val cloudMetadataInvalid =
                        cloudNameRaw == null ||
                            nameNeedsHeal(cloudNameRaw) ||
                            (snap.get("targetCount") as? Long)
                                ?.let { it in 1L..MAX_COUNT } != true
                    val metadataRides =
                        counter.metadataPendingSync ||
                            cloudMetadataInvalid
                    // Round 46 Area A F1: judge the fresh
                    // snap whole-doc once; every branch
                    // below rides the repair for fields
                    // it does not write (manualEdit -5
                    // denied delta/metadata, a non-map /
                    // >16 deltaPushIds denied metadata,
                    // userId/createdAt denied all).
                    val repair = cloudCounterRepairFields(
                        snap.data, uid, deviceKey
                    )
                    if (isManualEdit &&
                        isManualCounterConflicted(
                            uid, counter, cloudCount, record = false,
                            collectStaleClears = txStaleClears
                        )
                    ) {
                        txConflicts.add(
                            ManualEditConflict(
                                counterConflictKey(counter.id), counter.currentCount,
                                cloudCount, uid, counter.name
                            )
                        )
                        null
                    } else if (isManualEdit) {
                        // Manual edits keep the absolute-set semantics
                        // (Fix 118/120) — a correction is authoritative,
                        // not a delta. The write is unconditional: it
                        // stamps the correction flag even when the count
                        // is unchanged, so the other phone adopts it.
                        // Round 6 Area A P2: name/target ride
                        // only when metadata-pending — a
                        // count-only manual edit must not revert
                        // a newer cloud rename.
                        val updatePayload = mutableMapOf<String, Any>(
                            "currentCount" to pushCurrent,
                            "clientUpdatedAt" to pushStamp,
                            "manualEditAtMillis" to pushStamp,
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                        if (metadataRides) {
                            updatePayload["name"] = pushName
                            updatePayload["targetCount"] = pushTarget
                        }
                        tx.update(
                            docRef,
                            withCloudRepair(updatePayload, repair)
                        )
                        pushCurrent
                    } else if (pendingPush != null &&
                        deltaStampAlreadyLanded(
                            parseDeltaStamps(
                                snap.get("deltaPushIds"),
                                deviceKey
                            ),
                            deviceKey, pendingPush.pushId
                        )
                    ) {
                        // Round 17 Area A P1: delta already
                        // landed — no second increment;
                        // metadata still rides if pending.
                        landedAlready = pendingPush
                        val metadataPayload =
                            if (metadataRides) {
                                mapOf<String, Any>(
                                    "name" to pushName,
                                    "targetCount" to pushTarget,
                                    "clientUpdatedAt" to pushStamp,
                                    "updatedAt" to FieldValue.serverTimestamp()
                                )
                            } else {
                                emptyMap()
                            }
                        if (metadataPayload.isNotEmpty() ||
                            repair.isNotEmpty()
                        ) {
                            tx.update(
                                docRef,
                                withCloudRepair(
                                    metadataPayload, repair
                                )
                            )
                        }
                        cloudCount
                    } else {
                        // Fix 186: delta sync. The baseline is
                        // lastSyncedCount, or the current cloud count on
                        // first run (migration: -1). A non-positive delta
                        // means nothing new to send.
                        val baseline = if (counter.lastSyncedCount >= 0L) {
                            counter.lastSyncedCount
                                .coerceIn(0L, MAX_COUNT)
                        } else {
                            cloudCount
                        }
                        val delta = saturatingDelta(pushCurrent, baseline)
                        if (delta > 0L) {
                            // Round 12 Area A P3-5: counter
                            // twin of the day cap — never
                            // increment the real doc past
                            // MAX_COUNT; write the capped
                            // absolute value at/over cap.
                            // Round 46 Area A F1: no
                            // increment on a corrupt raw
                            // count (day twin).
                            val countWrite: Any =
                                if (!cloudCountNeedsRepair(
                                        snap.get("currentCount")
                                    ) &&
                                    deltaPushWithinCap(cloudCount, delta)
                                ) {
                                    FieldValue.increment(delta)
                                } else {
                                    cappedDeltaFinalCount(cloudCount, delta)
                                }
                            val updatePayload = mutableMapOf<String, Any>(
                                "currentCount" to countWrite,
                                "clientUpdatedAt" to pushStamp,
                                "updatedAt" to FieldValue.serverTimestamp()
                            )
                            // Round 17 Area A P1: stamp in the
                            // same update as the increment.
                            pendingPush?.let { pending ->
                                updatePayload["deltaPushIds"] =
                                    mergedDeltaStamps(
                                        parseDeltaStamps(
                                            snap.get("deltaPushIds"),
                                            deviceKey
                                        ),
                                        deviceKey, pending.pushId
                                    )
                            }
                            if (metadataRides) {
                                updatePayload["name"] = pushName
                                updatePayload["targetCount"] = pushTarget
                            }
                            tx.update(
                                docRef,
                                withCloudRepair(updatePayload, repair)
                            )
                            cappedDeltaFinalCount(cloudCount, delta)
                        } else {
                            // Round 3 Area A P1-1: delta 0 must still
                            // push rename/target metadata — the old
                            // no-write return let reconcile mark the
                            // row synced, so a rename never reached
                            // the cloud and the next pull reverted it.
                            // Round 6 Area A P2: only when metadata
                            // is actually pending — the
                            // unconditional write reverted a newer
                            // cloud rename on every tap-only sync.
                            val metadataPayload =
                                if (metadataRides) {
                                    mapOf<String, Any>(
                                        "name" to pushName,
                                        "targetCount" to pushTarget,
                                        "clientUpdatedAt" to pushStamp,
                                        "updatedAt" to FieldValue.serverTimestamp()
                                    )
                                } else {
                                    emptyMap()
                                }
                            if (metadataPayload.isNotEmpty() ||
                                repair.isNotEmpty()
                            ) {
                                tx.update(
                                    docRef,
                                    withCloudRepair(
                                        metadataPayload, repair
                                    )
                                )
                            }
                            cloudCount
                        }
                    }
                }
            }.awaitSyncWrite("counter push")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, "$collectionPath/${counter.id}", auth)
            throw e
        }
        if (tombstoned) throw deletedAccountException()
        recordManualEditConflicts(txConflicts)
        txStaleClears.forEach { clearManualEditConflict(uid, it) }
        // Round 19 Area A P3-3: a landed manual absolute
        // set supersedes any pending delta record, but the
        // clear now happens in reconcilePushedCounter AFTER
        // the baseline is accounted — clearing here, before
        // a reconcile that could no-op (row re-edited
        // mid-push) or throw, left the baseline stale and
        // the next manual check read our own absolute set
        // as a cloud-moved conflict. Both callers reconcile
        // whenever result != null.
        return CounterPushOutcome(
            result, landedAlready,
            deltaClaimed = pendingPush != null && result != null
        )
    }

    /**
     * Fix 186: three-way reconciliation after a custom-counter push,
     * mirroring pushPendingDaysRaceSafeBatch's reconciliation. A row
     * that grew past the pushed cloud count keeps its taps pending but
     * re-baselines to the pushed count (next push sends only the
     * remainder); a row the cloud overtook adopts the cloud count; any
     * other unchanged row is marked synced to the pushed count. A row
     * that changed since the push snapshot stays pending for its own
     * push — never cleared unpushed.
     */
    // Round 1 Area A: NonCancellable, mirroring the daily reconciliation
    // (Fix 185). The sync timeout could fire between the transaction
    // commit in pushCustomCounterToCloud and these baseline writes —
    // the delta already landed in the cloud but the baseline never
    // moved, so the next sync re-sent the same delta and
    // double-counted those taps.
    // Internal as a test seam (Round 18 Area A P3-1).
    internal suspend fun reconcilePushedCounter(
        rawSnapshot: CustomCounterEntity,
        rawFinalCount: Long,
        // Round 17 Area A P1: set when the delta stamp was
        // already landed — reconcile from the record's
        // ORIGINAL snapshot so taps since then stay pending
        // as the remainder instead of being rebased away.
        landedAlready: PendingDeltaPush? = null,
        deltaClaimed: Boolean = false
    ) = withContext(NonCancellable) {
        val accounted = reconcilePushedCounterLocked(
            rawSnapshot, rawFinalCount, landedAlready,
            deltaClaimed
        )
        // Round 18 Area A P3-1: clear ONLY after a
        // successful rebase, matching the day twin. The
        // old finally{} cleared even when the rebase
        // threw — baseline stayed stale, the record was
        // gone, and the next sync claimed a FRESH pushId
        // and re-sent the landed delta (double-count).
        // A throw now keeps the record, so the retry
        // reuses the pushId and reconciles as
        // landed-already.
        // Round 19 Area A P3-3: likewise a NO-OP reconcile
        // (manual edit mid-push, baseline not accounted)
        // keeps the record — clear only when accounted.
        if (accounted) {
            clearPendingDeltaPush(
                rawSnapshot.userId, DELTA_KIND_COUNTER,
                rawSnapshot.id
            )
        }
    }

    /** True when the landed value was accounted in the
     *  row (rebase / baseline advance / compare-and-
     *  clear), so the pending record is spent. */
    private suspend fun reconcilePushedCounterLocked(
        rawSnapshot: CustomCounterEntity,
        rawFinalCount: Long,
        landedAlready: PendingDeltaPush?,
        deltaClaimed: Boolean = false
    ): Boolean {
        val snapshot = if (landedAlready != null) {
            rawSnapshot.copy(
                currentCount = landedAlready.snapshotCount,
                updatedAtMillis =
                    landedAlready.snapshotUpdatedAtMillis,
                lastSyncedCount = landedAlready.baseline
            )
        } else {
            rawSnapshot
        }
        val finalCount = rawFinalCount.coerceIn(0L, MAX_COUNT)
        // Deleted row: nothing to account, record spent.
        val localAfter = customDao.getCounter(snapshot.id)
            ?: return true
        // Round 17 Area A P1: claimed delta (applied or
        // already landed) always rebases — see the day
        // twin in pushPendingDaysRaceSafeBatch.
        if ((deltaClaimed || landedAlready != null) &&
            !localAfter.isManualEdit
        ) {
            val rebasedRows = customDao.rebaseCounterAfterPush(
                snapshot.id, snapshot.currentCount, finalCount,
                snapshotUpdatedAtMillis = snapshot.updatedAtMillis,
                snapshotName = snapshot.name,
                snapshotTargetCount = snapshot.targetCount
            )
            if (rebasedRows > 0) return true
            // P3-3: manual edit landed between read and
            // rebase — account the landed delta as the
            // baseline, manual row preserved (day twin).
            val fresh = customDao.getCounter(snapshot.id)
                ?: return true
            if (manualEditReconcileAdvancesBaseline(
                    claimedDelta = true,
                    snapshotWasManual = snapshot.isManualEdit,
                    localIsManual = fresh.isManualEdit,
                    rowChangedSinceSnapshot = true
                )
            ) {
                customDao.updateCounterLastSyncedCount(
                    snapshot.id, finalCount
                )
                return true
            }
            return false
        }
        if (localAfter.currentCount > finalCount && !localAfter.isManualEdit) {
            // Round 3 Area A P1-1/P1-2: no delta was pushed (snapshot
            // at/below baseline) and the cloud is below the local
            // count (restored count the cloud never received) — keep
            // the local count pending, move only the baseline, and
            // the next sync uploads the difference. Rebasing here
            // lowered the restored count to the cloud value.
            if (snapshot.lastSyncedCount >= 0L &&
                snapshot.currentCount <= snapshot.lastSyncedCount &&
                finalCount < snapshot.currentCount
            ) {
                customDao.updateCounterLastSyncedCount(snapshot.id, finalCount)
                return true
            }
            // Round 1 Area A (manual-correction resurrection), mirroring
            // the daily reconciliation: rebase to the pushed cloud value
            // plus only taps after the push snapshot — keeping the local
            // count would re-send a corrected-away gap as a fresh delta.
            // Round 20 Area A P3-1: honour the row count (day
            // twin) — a manual edit racing the rebase no-ops
            // it, and returning accounted cleared the pending
            // record over a stale baseline.
            val rebasedRows = customDao.rebaseCounterAfterPush(
                snapshot.id, snapshot.currentCount, finalCount,
                snapshotUpdatedAtMillis = snapshot.updatedAtMillis,
                snapshotName = snapshot.name,
                snapshotTargetCount = snapshot.targetCount
            )
            if (rebasedRows > 0) return true
            val fresh = customDao.getCounter(snapshot.id)
                ?: return true
            if (reconcileAccountedAfterRebase(
                    rebasedRows, fresh.lastSyncedCount,
                    finalCount
                )
            ) return true
            if (manualEditReconcileAdvancesBaseline(
                    claimedDelta =
                        deltaClaimed || landedAlready != null,
                    snapshotWasManual = snapshot.isManualEdit,
                    localIsManual = fresh.isManualEdit,
                    rowChangedSinceSnapshot = true
                )
            ) {
                customDao.updateCounterLastSyncedCount(
                    snapshot.id, finalCount
                )
                return true
            }
            return false
        }
        if (finalCount > localAfter.currentCount && !localAfter.isManualEdit) {
            // Round 2 Area A P3-10: atomic compare-and-adopt — an edit
            // landing between the read above and this write stays
            // pending instead of being overwritten/cleared.
            var adoptedRows = 0
            if (localAfter.currentCount == snapshot.currentCount && localAfter.updatedAtMillis == snapshot.updatedAtMillis) {
                adoptedRows =
                    customDao.adoptCloudCounterCountIfUnchanged(
                        snapshot.id, snapshot.currentCount, snapshot.updatedAtMillis,
                        finalCount, System.currentTimeMillis(),
                        name = snapshot.name, targetCount = snapshot.targetCount
                    )
            }
            if (adoptedRows > 0) return true
            // Round 21 Area A P3-5: changed-row twin of
            // the mark-synced branch below (day twin in
            // pushPendingDaysRaceSafeBatch) — re-read: a
            // deleted row accounts, a baseline already at
            // the landed value accounts, and a manual
            // edit landing after the localAfter read
            // advances ONLY the baseline so the pending
            // record is spent honestly.
            val fresh = customDao.getCounter(snapshot.id)
                ?: return true
            if (reconcileAccountedAfterRebase(
                    adoptedRows, fresh.lastSyncedCount,
                    finalCount
                )
            ) return true
            if (manualEditReconcileAdvancesBaseline(
                    claimedDelta =
                        deltaClaimed || landedAlready != null,
                    snapshotWasManual = snapshot.isManualEdit,
                    localIsManual = fresh.isManualEdit,
                    rowChangedSinceSnapshot = true
                )
            ) {
                customDao.updateCounterLastSyncedCount(
                    snapshot.id, finalCount
                )
                return true
            }
            return false
        }
        var markedRows = 0
        if (localAfter.currentCount == snapshot.currentCount && localAfter.updatedAtMillis == snapshot.updatedAtMillis) {
            markedRows =
                customDao.markCounterSyncedIfUnchangedAnyManual(
                    snapshot.id, snapshot.currentCount, snapshot.updatedAtMillis, finalCount,
                    name = snapshot.name, targetCount = snapshot.targetCount
                )
        }
        if (markedRows > 0) return true
        // Round 19 Area A P3-3: manual edit mid-push (see
        // day twin) — preserve the manual row, advance
        // only the baseline to the value we landed, and
        // only then is the pending record spent.
        if (manualEditReconcileAdvancesBaseline(
                claimedDelta =
                    deltaClaimed || landedAlready != null,
                snapshotWasManual = snapshot.isManualEdit,
                localIsManual = localAfter.isManualEdit,
                rowChangedSinceSnapshot = true
            )
        ) {
            customDao.updateCounterLastSyncedCount(
                snapshot.id, finalCount
            )
            return true
        }
        return false
    }

    /**
     * Await a Task with a timeout that respects landing: on
     * timeout, a completed task yields its real result; an
     * incomplete one throws [DeleteLandingUnknownException]
     * (the write may still land — see companion).
     */
    private suspend fun <T> awaitLanding(
        task: com.google.android.gms.tasks.Task<T>,
        timeoutMs: Long,
        phase: String
    ): T {
        if (timeoutMs <= 0L) {
            throw DeleteLandingUnknownException(
                "$phase did not start before the delete deadline"
            )
        }
        val result = withTimeoutOrNull(timeoutMs) { task.await() }
        if (result != null || task.isComplete) {
            // await() again on a completed task returns/throws
            // its real outcome without suspending materially.
            return task.await()
        }
        throw DeleteLandingUnknownException(
            "$phase timed out and may still land — please retry delete to finish."
        )
    }

    suspend fun deleteAllUserData(
        userId: String,
        // Round 7 Area A P1: absolute deadline for the whole
        // delete (VM passes guard-begin + total budget, under
        // the guard expiry); every phase draws from it.
        deadlineMillis: Long = System.currentTimeMillis() +
            com.example.widget.WidgetAndFloatingBridge.DELETE_TOTAL_BUDGET_MILLIS
    ): Result<Unit> {
        // Round 4 Area A P1: delete runs under syncMutex — the same
        // lock as sync/export/restore. Before, a sync in flight (or
        // starting mid-delete) could push counts back after the
        // tombstone/wipe, recreate docs the wipe had removed, or
        // resurrect the profile; an export/restore racing the delete
        // read/wrote half-deleted state. Delete now waits for the
        // in-flight sync, and every sync/export/restore starting
        // during the delete queues behind it (sync tryLock fails
        // fast and retries later, by then signed out).
        // Round 16 Area A P1-2: the wait is BOUNDED (and never
        // past the delete deadline). A detached sync with
        // landing-unknown writes holds the mutex until they
        // settle; delete fails landing-unknown — persisted
        // guard kept, retry delete finishes — instead of
        // hanging past guard expiry behind it.
        val waitMs = minOf(
            DELETE_SYNC_MUTEX_WAIT_MS,
            deadlineMillis - System.currentTimeMillis()
        )
        if (!tryAcquireMutexBounded(syncMutex, waitMs)) {
            return Result.failure(
                DeleteLandingUnknownException(
                    "Sync is still finishing and may still land — " +
                        "please retry delete to finish."
                )
            )
        }
        return try {
            val outcome =
                deleteAllUserDataLocked(userId, deadlineMillis)
            // Round 17 Area A P1: a deleted account leaves
            // no pending delta records behind (a same-uid
            // re-signup must not inherit a stamp skip).
            if (outcome.isSuccess) {
                clearPendingDeltaPushesForUser(userId)
            }
            outcome
        } finally {
            syncMutex.unlock()
        }
    }

    private suspend fun deleteAllUserDataLocked(userId: String, deadlineMillis: Long): Result<Unit> {
        return try {
            val uid = requireUserId()
            require(uid == userId) { "Authenticated UID mismatch." }
            fun phaseBudget(cap: Long = DELETE_PHASE_TIMEOUT_MS): Long =
                deletePhaseBudgetMillis(deadlineMillis, cap)

            // Fix 121 (Round 7 delete redesign — PROVEN broken 30 Nov by the
            // owner's own phone test): the old order deleted the Auth
            // account FIRST, then tried to wipe cloud docs — but every
            // delete rule requires isSignedIn(), so the post-Auth-delete
            // wipe was DENIED and the profile + counts stayed in the cloud
            // forever (totals never dropped). New order, while still signed
            // in: (1) write the deletion TOMBSTONE on the profile doc —
            // deleted=true + setupCompleted=false, so the hourly aggregate
            // drops this user at once and no stale device can re-sync or
            // recreate the account (the Fix 121 sync guard above refuses
            // tombstoned profiles); (2) tombstone the owner's announcements
            // (S6-P3-1) so they vanish from every phone; (3) wipe the
            // day/counter docs while still signed in (Fix 322 Step 2 —
            // the old post-Auth wipe was denied by the rules);
            // (4) delete Auth; (5) local wipe as before. The profile tombstone is
            // REQUIRED — if it fails (offline), nothing is deleted and the
            // user stays signed in to retry, like the P1-2 Auth failure.
            // (P1-2, Round 1, still holds: Auth delete needs a recent
            // login, and the UI re-authenticates before this call — so a
            // tombstone followed by a failed Auth delete is rare and
            // retryable; the tombstone write is idempotent.)
            // Fix 177 (Round 10 L5-P3-7): group leaves ran before this call
            // (MainViewModel delete loop → GroupRepository.leaveGroup), whose
            // cloud removal is best-effort with a pending-leave flag
            // (markPendingLeaveSync). The flag IS consumed — but only
            // for SELF-leaves, and only while the SAME uid signs in:
            // refreshGroupsFromServer retries a pending leave only when
            // its uid matches the signed-in user (Fix 179 guard) and
            // only clears the flag when the cloud removal lands
            // (GroupManager), called on login and on hub refresh — so a
            // failed self-leave is retried, not silently dropped, while
            // the user keeps using the app. Owner-removals of OTHER
            // members are NOT in that set: R12-A-P2-1 (Round 13) keeps
            // them in a separate pending-owner-remove set, retried with
            // the TARGET uid while the remover is still an owner, and
            // the merge keeps a pending-removed member out until the
            // retry lands. Two residuals remain, both outside this file:
            // (a) the cloud wipe can still fail (network); leftover
            // day/counter docs then depend on the daily
            // one-crore-deleted-cleanup cron — the scheduler reports
            // it has NOT run yet (next run 03:30 PKT 1 Dec 2026), so
            // no recent run could be confirmed from here; (b) a
            // failed leave at delete time no longer orphans the user
            // — Fix 322 Step 2 makes deleteAccount pass
            // requireCloudLeave, so the delete aborts instead of
            // proceeding, and the pending set is keyed "groupId|uid"
            // (Fix 179) so a later account's refresh SKIPS it instead
            // of retrying it under the wrong uid.
            val firebaseUser = auth.currentUser
                ?: return Result.failure(
                    IllegalStateException("You're not signed in. Please sign in again and retry delete.")
                )
            require(firebaseUser.uid == uid) { "Authenticated UID mismatch." }
            val userDocRef = firestore.collection("users").document(uid)
            // Fix 125 (Round 8 S-P2-4): a merge-set on a NON-EXISTENT
            // profile doc is evaluated as a CREATE by the rules, and the
            // users create rule requires the full profile key set — so the
            // tombstone write is DENIED for a never-synced account, forever,
            // with a message blaming the connection. If no cloud profile
            // exists there is nothing in the cloud to guard: skip the
            // tombstone and proceed to Auth delete + local wipe. An
            // unreadable existence check (offline) keeps the old behaviour
            // — attempt the tombstone and fail safe.
            // Round 3 Area A P2-1: remember the ORIGINAL setupCompleted
            // so a failed Auth delete restores it exactly — the old
            // rollback hardcoded true, flipping a never-setup account
            // to setup-complete.
            var originalSetupCompleted = profileDao.getProfile(uid)?.setupCompleted ?: false
            // Round 6 Area A P2/P2: existence is a destructive
            // decision (skip tombstone) — server-only, and every
            // delete phase is timeout-bounded so a hung network
            // call cannot hold the deletion guard forever.
            val profileExists: Boolean? = try {
                val snap = withTimeoutOrNull(phaseBudget()) {
                    userDocRef.get(Source.SERVER).await()
                } ?: throw TimeoutException("profile existence check timed out")
                if (snap.exists()) {
                    originalSetupCompleted =
                        runCatching { snap.getBoolean("setupCompleted") }.getOrNull()
                            ?: originalSetupCompleted
                }
                snap.exists()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            var tombstoneMillis = 0L
            if (profileExists != false) {
                try {
                    tombstoneMillis = System.currentTimeMillis()
                    awaitLanding(
                        userDocRef.set(
                            mapOf(
                                "deleted" to true,
                                "deletedAtMillis" to tombstoneMillis,
                                "setupCompleted" to false,
                                "updatedAt" to FieldValue.serverTimestamp()
                            ),
                            SetOptions.merge()
                        ),
                        phaseBudget(),
                        "tombstone write"
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: DeleteLandingUnknownException) {
                    // May still land: no plain-failure restore.
                    return Result.failure(e)
                } catch (e: Exception) {
                    // Fix 125 (Round 8 S-P2-4): a rules denial is not a
                    // connection problem — say so instead of blaming the
                    // connection forever.
                    val denied = (e as? com.google.firebase.firestore.FirebaseFirestoreException)
                        ?.code == com.google.firebase.firestore.FirebaseFirestoreException.Code.PERMISSION_DENIED
                    return Result.failure(
                        IllegalStateException(
                            if (denied) "Could not mark your account for deletion — the server refused the change. Please retry delete."
                            else "Could not mark your account for deletion. Please check your connection and retry delete.",
                            e
                        )
                    )
                }
            }
            // Best-effort: tombstone the owner's announcements so they
            // leave every phone (S6-P3-1). A failure here must not block
            // the account deletion — the global-job cleanup is the backstop.
            try {
                val ownerEmail = firebaseUser.email?.trim().orEmpty()
                if (ownerEmail.isNotBlank()) {
                    val owned = withTimeoutOrNull(phaseBudget()) {
                        firestore.collection("announcements")
                            .whereEqualTo("authorEmail", ownerEmail)
                            .get(Source.SERVER).await()
                    } ?: throw TimeoutException("announcement lookup timed out")
                    for (doc in owned.documents) {
                        // Each tombstone draws from the same
                        // total budget — an unbounded per-doc
                        // loop summed past the guard expiry.
                        val remaining = phaseBudget(4_000L)
                        if (remaining <= 0L) break
                        writeAnnouncementTombstone(doc.id, remaining)
                    }
                }
            } catch (e: CancellationException) {
                // Round 3 Area A P3: cancellation is not a best-effort
                // failure — never swallow it.
                throw e
            } catch (_: Exception) {
                // Best-effort only; cleanup job is the backstop.
            }
            // Fix 322 Step 2 (9 Dec 2026, full A–Z audit): the wipe
            // runs BEFORE the Auth delete, while the user is still
            // signed in — the old order wiped after, when every
            // delete rule requires isSignedIn(), so it was DENIED
            // and the residue depended on the daily cleanup cron.
            // A failed wipe still proceeds to Auth delete (the
            // cleanup job is the backstop); a successful wipe leaves
            // no residue at all.
            val countsRef = userDocRef.collection("daily_counts")
            val customRef = userDocRef.collection("custom_counters")

            // Fix R5-S-P3-8 (Round 5): the marks are best-effort
            // ordering only — if the Auth delete below fails, the
            // surviving local rows re-push on the next sync because
            // they are marked pending here.
            dailyDao.markAllDaysPendingSync(uid)
            customDao.markAllCountersPendingSync(uid)

            // If the cloud wipe fails, the account is still deleted
            // below and retry is impossible after sign-out — so the
            // local wipe must still run and the call must NOT report
            // failure. Stranding counts under a dead UID plus a
            // "Delete failed, try again" message is worse than the
            // residue (orphaned cloud docs under a UID nobody can
            // sign into). Retry the wipe once for a transient
            // network drop, then proceed regardless and log it.
            var cloudWipeError: Exception? = null
            // Round 13 Area A P3-12: page through each
            // collection in bounded batches — the wipe loaded
            // EVERY day/counter doc into memory first (years
            // of days + up to 1,000 counters) before deleting
            // any. Each page is fetched with limit(), batch-
            // deleted, and the next page fetched, so memory
            // stays at one page however large the account is.
            // Fix 125 (Round 8 S-P3-1): the wipe must NOT delete the
            // profile doc itself — it holds the deletion tombstone,
            // the resurrection guard. Deleting it would silently
            // reopen Round 7 S-P2-2 the first time a wipe ever
            // succeeds. The cleanup job never deletes profile
            // docs either.
            suspend fun wipeCollectionPaged(
                collection: CollectionReference
            ) {
                var previousPageIds: Set<String> = emptySet()
                while (true) {
                    val snapshot = withTimeoutOrNull(phaseBudget()) {
                        collection.limit(DELETE_WIPE_PAGE_SIZE)
                            .get(Source.SERVER).await()
                    } ?: throw TimeoutException(
                        "cloud wipe list timed out"
                    )
                    if (snapshot.documents.isEmpty()) return
                    val pageIds = snapshot.documents
                        .map { it.id }.toSet()
                    if (!wipePageMadeProgress(
                            previousPageIds, pageIds
                        )
                    ) {
                        throw IllegalStateException(
                            "cloud wipe deletes are not landing"
                        )
                    }
                    previousPageIds = pageIds
                    val batch = firestore.batch()
                    for (doc in snapshot.documents) {
                        batch.delete(doc.reference)
                    }
                    // Landing-unknown wipe is still just
                    // residue (cleanup cron) — caught below
                    // as cloudWipeError, Auth delete proceeds.
                    awaitLanding(
                        batch.commit(), phaseBudget(),
                        "cloud wipe commit"
                    )
                    if (snapshot.size() < DELETE_WIPE_PAGE_SIZE) {
                        return
                    }
                }
            }
            for (attempt in 0..1) {
                try {
                    wipeCollectionPaged(countsRef)
                    wipeCollectionPaged(customRef)
                    cloudWipeError = null
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    handleFirestoreError(e, OperationType.DELETE, userDocRef.path, auth)
                    cloudWipeError = e
                    if (e is DeleteLandingUnknownException ||
                        phaseBudget() <= 0L
                    ) break
                }
            }
            if (cloudWipeError != null) {
                // Fix 121 (Round 7 delete redesign): the residue is now
                // bounded — the profile tombstone already dropped this user
                // from the aggregate and blocks re-sync, and the daily
                // cleanup job (cleanup-deleted-accounts.js) removes the
                // leftover day/counter docs server-side.
                Log.w(
                    "DuroodRepository",
                    "deleteAllUserData: cloud wipe failed before Auth delete for $uid; tombstone stands, daily cleanup removes the residue"
                )
            }

            // Round 16 Area A P1-1: the Auth delete is the
            // point of no return — it fires the auth-state
            // listener, which clears the ViewModel store.
            // The delete coroutine now runs in a non-VM
            // scope (MainViewModel), and this whole phase
            // (Auth delete + local wipe, or repush/rollback
            // on failure) is NonCancellable besides: a
            // cancellation landing here used to skip the
            // local wipe after the account was already
            // gone, stranding counts under the dead uid.
            return withContext(NonCancellable) {
                try {
                    awaitLanding(
                        firebaseUser.delete(),
                        phaseBudget(DELETE_AUTH_TIMEOUT_MS),
                        "auth delete"
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: DeleteLandingUnknownException) {
                    // The Auth account may already be gone: rolling
                    // the tombstone back / re-marking repush would
                    // resurrect a deleted account's profile. Retry
                    // delete finishes idempotently if it did not land.
                    if (auth.currentUser == null) {
                        dailyDao.deleteAllForUser(uid)
                        customDao.deleteAllForUser(uid)
                        profileDao.deleteProfile(uid)
                        clearAllManualEditConflicts(uid)
                        clearAllRecreatedCounters(uid)
                        setSyncWarning(uid, null)
                        return@withContext Result.success(Unit)
                    }
                    return@withContext Result.failure(e)
                } catch (e: Exception) {
                    // Fix 322 Step 2: the tombstone above stands while the
                    // user is still signed in — the next sync would hit the
                    // Fix 121 guard and fail blaming "another device".
                    // Roll it back so the account works again and the user
                    // can retry delete. Only when a tombstone was actually
                    // written (profileExists != false).
                    // Round 3 Area A P2-1: the cloud wipe above may have
                    // already deleted the day/counter docs. Surviving
                    // local rows must re-push as never-pushed (baseline
                    // -1): with the old baseline kept, the next sync's
                    // deleted-elsewhere purge hard-deleted every counter
                    // whose doc this delete itself had wiped.
                    dailyDao.markAllDaysForRepush(uid)
                    customDao.markAllCountersForRepush(uid)
                    if (profileExists != false) {
                        try {
                            // Conditional rollback: only undo OUR
                            // tombstone (same deletedAtMillis). A
                            // plain merge-set landing late — after a
                            // retry delete wrote a fresh tombstone —
                            // would un-delete the account mid-retry;
                            // the transaction re-checks at commit.
                            awaitLanding(
                                firestore.runTransaction { tx ->
                                    val snap = tx.get(userDocRef)
                                    val currentDeletedAt =
                                        runCatching { snap.getLong("deletedAtMillis") }
                                            .getOrNull() ?: 0L
                                    if (snap.exists() &&
                                        currentDeletedAt == tombstoneMillis
                                    ) {
                                        tx.set(
                                            userDocRef,
                                            mapOf(
                                                "deleted" to false,
                                                // Original value, not hardcoded true.
                                                "setupCompleted" to originalSetupCompleted,
                                                "deletedAtMillis" to FieldValue.delete()
                                            ),
                                            SetOptions.merge()
                                        )
                                    }
                                    null
                                },
                                phaseBudget(),
                                "tombstone rollback"
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            // Rollback is best-effort; the failure below
                            // still tells the user to retry delete.
                        }
                    }
                    return@withContext Result.failure(
                        IllegalStateException("Could not delete your account. Please sign in again and retry delete.", e)
                    )
                }


                dailyDao.deleteAllForUser(uid)
                customDao.deleteAllForUser(uid)
                profileDao.deleteProfile(uid)
                clearAllManualEditConflicts(uid)
                clearAllRecreatedCounters(uid)
                setSyncWarning(uid, null)
                Result.success(Unit)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    sealed class GlobalStatsLoadOutcome {
        data class Loaded(val stats: GlobalCounterStats, val fromServer: Boolean) : GlobalStatsLoadOutcome()
        data object ConfirmedMissing : GlobalStatsLoadOutcome()
        data class TransientUnavailable(
            val fallbackCached: GlobalCounterStats?,
            val failureReason: String? = null
        ) : GlobalStatsLoadOutcome()
    }

    suspend fun loadGlobalStats(
        context: Context,
        isOnline: Boolean,
        nowMillis: Long = System.currentTimeMillis()
    ): GlobalCounterStats? {
        return when (
            val outcome = loadGlobalStatsDetailed(
                context = context,
                isOnline = isOnline,
                forceWhenEmpty = false,
                nowMillis = nowMillis
            )
        ) {
            is GlobalStatsLoadOutcome.Loaded -> outcome.stats
            is GlobalStatsLoadOutcome.ConfirmedMissing -> null
            is GlobalStatsLoadOutcome.TransientUnavailable -> outcome.fallbackCached
        }
    }

    suspend fun loadGlobalStatsDetailed(
        context: Context,
        isOnline: Boolean,
        forceWhenEmpty: Boolean = false,
        nowMillis: Long = System.currentTimeMillis()
    ): GlobalStatsLoadOutcome = loadGlobalStatsWithFetcher(
        context = context,
        isOnline = isOnline,
        forceWhenEmpty = forceWhenEmpty,
        nowMillis = nowMillis,
        hasSignedInUser = auth.currentUser != null
    ) { cachedBeforeFetch ->
        val currentUser = auth.currentUser
        if (currentUser == null) {
            return@loadGlobalStatsWithFetcher GlobalStatsLoadOutcome.TransientUnavailable(
                fallbackCached = cachedBeforeFetch,
                failureReason = "AUTH_NULL"
            )
        }

        // Warm up Firebase Auth ID token outside globalStatsMutex so slow IPC never blocks cache ops
        runCatching {
            withTimeoutOrNull(1_500L) {
                currentUser.getIdToken(false).await()
            }
        }

        // Query ONLY the configured named database (R.string.firestore_database_id); never hit non-existent (default) DB.
        fetchGlobalStatsFromFirestore(
            db = firestore,
            dbLabel = "primary",
            cached = cachedBeforeFetch,
            nowMillis = nowMillis
        )
    }

    internal suspend fun loadGlobalStatsWithFetcher(
        context: Context,
        isOnline: Boolean,
        forceWhenEmpty: Boolean = false,
        nowMillis: Long = System.currentTimeMillis(),
        hasSignedInUser: Boolean = auth.currentUser != null,
        remoteFetcher: suspend (cached: GlobalCounterStats?) -> GlobalStatsLoadOutcome
    ): GlobalStatsLoadOutcome {
        val cachedBeforeFetch = globalStatsMutex.withLock {
            GlobalStatsCache.getCached(context)
        }
        val shouldAttempt = GlobalStatsCache.shouldFetchFromServer(cachedBeforeFetch, nowMillis, isOnline) ||
            (cachedBeforeFetch == null && forceWhenEmpty)
        if (!shouldAttempt) {
            val outcome = if (cachedBeforeFetch != null) {
                GlobalStatsLoadOutcome.Loaded(cachedBeforeFetch, fromServer = false)
            } else {
                GlobalStatsLoadOutcome.TransientUnavailable(null, failureReason = "OFFLINE_SKIPPED")
            }
            Log.i(
                GLOBAL_STATS_LOG_TAG,
                "loadGlobalStatsDetailed skipped network: outcome=${outcome::class.java.simpleName}, online=$isOnline, hasCached=${cachedBeforeFetch != null}"
            )
            return outcome
        }

        if (!hasSignedInUser) {
            val outcome = if (cachedBeforeFetch != null) {
                GlobalStatsLoadOutcome.Loaded(cachedBeforeFetch, fromServer = false)
            } else {
                GlobalStatsLoadOutcome.TransientUnavailable(null, failureReason = "AUTH_NULL")
            }
            Log.i(
                GLOBAL_STATS_LOG_TAG,
                "loadGlobalStatsDetailed skipped (auth.currentUser == null): outcome=${outcome::class.java.simpleName}"
            )
            return outcome
        }

        // Network calls happen strictly OUTSIDE globalStatsMutex so a stalled read cannot wedge later refreshes.
        // Round 16 Area A P3-2: claim the fetch-start
        // sequence before the network call. Server
        // outcomes apply only if no newer load/listener
        // outcome applied meanwhile — a stale
        // ConfirmedMissing used to clear the cache a
        // newer load had just saved (and the VM then
        // nulled the total + stopped recovery).
        val fetchSeq = claimGlobalStatsFetchSeq()
        val remoteOutcome = remoteFetcher(cachedBeforeFetch)

        return when (remoteOutcome) {
            is GlobalStatsLoadOutcome.Loaded -> {
                // P3-6: persist only server loads — re-saving a
                // cache-source copy risks stamping its (possibly
                // unknown) fetch time over the real one.
                if (remoteOutcome.fromServer) {
                    val applied = globalStatsMutex.withLock {
                        if (tryApplyGlobalStatsServerSeq(fetchSeq)) {
                            GlobalStatsCache.saveCached(
                                context, remoteOutcome.stats
                            )
                            true
                        } else {
                            false
                        }
                    }
                    if (!applied) {
                        val latest = globalStatsMutex.withLock {
                            GlobalStatsCache.getCached(context)
                        }
                        Log.w(
                            GLOBAL_STATS_LOG_TAG,
                            "loadGlobalStatsDetailed stale Loaded discarded (seq=$fetchSeq)"
                        )
                        return if (latest != null) {
                            GlobalStatsLoadOutcome.Loaded(
                                latest, fromServer = false
                            )
                        } else {
                            GlobalStatsLoadOutcome
                                .TransientUnavailable(
                                    null,
                                    failureReason = "STALE_LOADED"
                                )
                        }
                    }
                }
                Log.i(
                    GLOBAL_STATS_LOG_TAG,
                    "loadGlobalStatsDetailed outcome=Loaded(total=${remoteOutcome.stats.totalCount}, users=${remoteOutcome.stats.userCount}, fromServer=${remoteOutcome.fromServer})"
                )
                remoteOutcome
            }

            is GlobalStatsLoadOutcome.ConfirmedMissing -> {
                val applied = globalStatsMutex.withLock {
                    if (tryApplyGlobalStatsServerSeq(fetchSeq)) {
                        GlobalStatsCache.clearCache(context)
                        true
                    } else {
                        false
                    }
                }
                if (!applied) {
                    val latest = globalStatsMutex.withLock {
                        GlobalStatsCache.getCached(context)
                    }
                    Log.w(
                        GLOBAL_STATS_LOG_TAG,
                        "loadGlobalStatsDetailed stale ConfirmedMissing discarded (seq=$fetchSeq)"
                    )
                    return if (latest != null) {
                        GlobalStatsLoadOutcome.Loaded(
                            latest, fromServer = false
                        )
                    } else {
                        GlobalStatsLoadOutcome
                            .TransientUnavailable(
                                null,
                                failureReason = "STALE_MISSING"
                            )
                    }
                }
                Log.w(GLOBAL_STATS_LOG_TAG, "loadGlobalStatsDetailed outcome=ConfirmedMissing")
                GlobalStatsLoadOutcome.ConfirmedMissing
            }

            is GlobalStatsLoadOutcome.TransientUnavailable -> {
                val latestCached = globalStatsMutex.withLock {
                    GlobalStatsCache.getCached(context)
                } ?: remoteOutcome.fallbackCached ?: cachedBeforeFetch
                Log.w(
                    GLOBAL_STATS_LOG_TAG,
                    "loadGlobalStatsDetailed outcome=TransientUnavailable(hasFallbackCached=${latestCached != null}, reason=${remoteOutcome.failureReason})"
                )
                GlobalStatsLoadOutcome.TransientUnavailable(
                    fallbackCached = latestCached,
                    failureReason = remoteOutcome.failureReason
                )
            }
        }
    }

    private suspend fun fetchGlobalStatsFromFirestore(
        db: FirebaseFirestore,
        dbLabel: String,
        cached: GlobalCounterStats?,
        nowMillis: Long
    ): GlobalStatsLoadOutcome {
        val docRef = db.collection("stats").document("global")
        return try {
            val snapshot = fetchGlobalDocWithRetry(docRef)
            val rawMap = snapshot.data ?: buildMap<String, Any?> {
                runCatching { snapshot.get("totalCount") }.getOrNull()?.let { put("totalCount", it) }
                runCatching { snapshot.get("userCount") }.getOrNull()?.let { put("userCount", it) }
                runCatching { snapshot.get("sentMilestones") }.getOrNull()?.let { put("sentMilestones", it) }
                runCatching { snapshot.get("milestonesSent") }.getOrNull()?.let { put("milestonesSent", it) }
                runCatching { snapshot.get("milestones") }.getOrNull()?.let { put("milestones", it) }
            }.takeIf { it.isNotEmpty() }

            val parsed = GlobalStatsCache.parseGlobalStatsDocument(
                exists = snapshot.exists(),
                data = rawMap,
                // P3-6: 0 = unknown fetch time, never 1 (poison).
                fetchedAtMillis = if (snapshot.metadata.isFromCache) (cached?.fetchedAtMillis ?: 0L) else nowMillis
            )
            when {
                parsed != null -> {
                    val fromServer = !snapshot.metadata.isFromCache
                    Log.i(
                        GLOBAL_STATS_LOG_TAG,
                        "fetchGlobalStatsFromFirestore($dbLabel) outcome=Loaded(total=${parsed.totalCount}, users=${parsed.userCount}, fromServer=$fromServer)"
                    )
                    GlobalStatsLoadOutcome.Loaded(parsed, fromServer = fromServer)
                }

                !snapshot.exists() && !snapshot.metadata.isFromCache -> {
                    Log.w(
                        GLOBAL_STATS_LOG_TAG,
                        "fetchGlobalStatsFromFirestore($dbLabel) outcome=ConfirmedMissing(exists=${snapshot.exists()}, fromCache=${snapshot.metadata.isFromCache})"
                    )
                    GlobalStatsLoadOutcome.ConfirmedMissing
                }

                else -> {
                    val unresolvedReason = "UNRESOLVED(exists=${snapshot.exists()},fromCache=${snapshot.metadata.isFromCache},hasData=${rawMap != null})"
                    Log.w(
                        GLOBAL_STATS_LOG_TAG,
                        "fetchGlobalStatsFromFirestore($dbLabel) outcome=TransientUnavailable($unresolvedReason)"
                    )
                    GlobalStatsLoadOutcome.TransientUnavailable(cached, failureReason = unresolvedReason)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val firestoreCode = (e as? com.google.firebase.firestore.FirebaseFirestoreException)?.code?.name
            val reason = firestoreCode ?: "${e::class.java.simpleName}: ${e.message}"
            Log.w(
                GLOBAL_STATS_LOG_TAG,
                "fetchGlobalStatsFromFirestore($dbLabel) outcome=TransientUnavailable reason=$reason"
            )
            handleFirestoreError(e, OperationType.GET, docRef.path, auth)
            GlobalStatsLoadOutcome.TransientUnavailable(cached, failureReason = reason)
        }
    }

    private suspend fun fetchGlobalDocWithRetry(
        docRef: com.google.firebase.firestore.DocumentReference,
        timeoutMs: Long = GLOBAL_STATS_FETCH_TIMEOUT_MS
    ): com.google.firebase.firestore.DocumentSnapshot = fetchGlobalWithTimeoutRetry(
        timeoutMs = timeoutMs,
        fetchServer = { docRef.get(Source.SERVER).await() },
        fetchDefault = { docRef.get().await() }
    )

    internal suspend fun <T : Any> fetchGlobalWithTimeoutRetry(
        timeoutMs: Long = GLOBAL_STATS_FETCH_TIMEOUT_MS,
        backoffDelays: LongArray = longArrayOf(350L),
        refreshAuthToken: suspend () -> Unit = {
            runCatching {
                withTimeoutOrNull(1_000L) {
                    auth.currentUser?.getIdToken(false)?.await()
                }
            }
        },
        fetchServer: suspend () -> T,
        fetchDefault: suspend () -> T
    ): T {
        var lastError: Exception? = null
        for (attempt in 0..backoffDelays.size) {
            try {
                val serverResult = withTimeoutOrNull(timeoutMs) {
                    fetchServer()
                }
                if (serverResult != null) {
                    return serverResult
                }
                lastError = TimeoutException(
                    "Timed out reading stats/global from server after ${timeoutMs}ms (attempt ${attempt + 1})"
                )
                Log.w(
                    GLOBAL_STATS_LOG_TAG,
                    "stats/global Source.SERVER timeout after ${timeoutMs}ms (attempt ${attempt + 1})"
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                Log.w(
                    GLOBAL_STATS_LOG_TAG,
                    "stats/global Source.SERVER failed on attempt ${attempt + 1}: ${e::class.java.simpleName}: ${e.message}"
                )
            }
            if (attempt < backoffDelays.size) {
                delay(backoffDelays[attempt])
                refreshAuthToken()
            }
        }
        return try {
            val defaultResult = withTimeoutOrNull(timeoutMs) {
                fetchDefault()
            }
            if (defaultResult != null) {
                defaultResult
            } else {
                Log.w(GLOBAL_STATS_LOG_TAG, "stats/global default-source timeout after ${timeoutMs}ms")
                throw lastError ?: TimeoutException("Timed out reading stats/global default source after ${timeoutMs}ms")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(
                GLOBAL_STATS_LOG_TAG,
                "stats/global default-source failed: ${e::class.java.simpleName}: ${e.message}"
            )
            throw lastError ?: e
        }
    }

    fun observeGlobalStatsOnce(
        context: Context,
        // Round 10 Area A P3-6: fromServer distinguishes the
        // first cache-source snapshot from the server snapshot —
        // callers must not stop recovery on the cache copy.
        onStatsLoaded: (GlobalCounterStats, Boolean) -> Unit,
        onConfirmedMissing: () -> Unit = {},
        onError: (Exception) -> Unit = {}
    ): (() -> Unit)? {
        if (auth.currentUser == null) {
            Log.w(GLOBAL_STATS_LOG_TAG, "observeGlobalStatsOnce skipped: auth.currentUser is null")
            return null
        }
        val docRef = firestore.collection("stats").document("global")
        val registration = docRef.addSnapshotListener { snapshot, error ->
            if (error != null) {
                Log.w(
                    GLOBAL_STATS_LOG_TAG,
                    "observeGlobalStatsOnce listener error: ${error::class.java.simpleName}: ${error.message}"
                )
                handleFirestoreError(error, OperationType.GET, docRef.path, auth)
                onError(error)
                return@addSnapshotListener
            }
            if (snapshot == null) {
                val missingSnapshotError = IllegalStateException("stats/global listener received null snapshot")
                Log.w(GLOBAL_STATS_LOG_TAG, "observeGlobalStatsOnce null snapshot")
                onError(missingSnapshotError)
                return@addSnapshotListener
            }
            val nowMillis = System.currentTimeMillis()
            val rawMap = snapshot.data ?: buildMap<String, Any?> {
                runCatching { snapshot.get("totalCount") }.getOrNull()?.let { put("totalCount", it) }
                runCatching { snapshot.get("userCount") }.getOrNull()?.let { put("userCount", it) }
                runCatching { snapshot.get("sentMilestones") }.getOrNull()?.let { put("sentMilestones", it) }
                runCatching { snapshot.get("milestonesSent") }.getOrNull()?.let { put("milestonesSent", it) }
                runCatching { snapshot.get("milestones") }.getOrNull()?.let { put("milestones", it) }
            }.takeIf { it.isNotEmpty() }
            val parsed = GlobalStatsCache.parseGlobalStatsDocument(
                exists = snapshot.exists(),
                data = rawMap,
                fetchedAtMillis = if (snapshot.metadata.isFromCache) (GlobalStatsCache.getCached(context)?.fetchedAtMillis ?: 0L) else nowMillis
            )
            if (parsed != null) {
                // P3-6: saveCached refuses implausible fetch
                // times, so a cache snapshot cannot poison it.
                // Round 16 Area A P3-2: a server listener
                // event is the freshest outcome — claim a
                // fresh sequence under the seq lock (with
                // the cache write) so any fetch started
                // before it applies as stale.
                if (!snapshot.metadata.isFromCache) {
                    withGlobalStatsSeqLock {
                        claimFreshGlobalStatsServerSeq()
                        GlobalStatsCache.saveCached(context, parsed)
                    }
                } else {
                    GlobalStatsCache.saveCached(context, parsed)
                }
                Log.i(
                    GLOBAL_STATS_LOG_TAG,
                    "observeGlobalStatsOnce outcome=Loaded(total=${parsed.totalCount}, users=${parsed.userCount}, fromServer=${!snapshot.metadata.isFromCache})"
                )
                onStatsLoaded(parsed, !snapshot.metadata.isFromCache)
            } else if (!snapshot.exists() && !snapshot.metadata.isFromCache) {
                withGlobalStatsSeqLock {
                    claimFreshGlobalStatsServerSeq()
                    GlobalStatsCache.clearCache(context)
                }
                Log.w(GLOBAL_STATS_LOG_TAG, "observeGlobalStatsOnce outcome=ConfirmedMissing")
                onConfirmedMissing()
            } else {
                Log.d(
                    GLOBAL_STATS_LOG_TAG,
                    "observeGlobalStatsOnce ignored unresolved snapshot (exists=${snapshot.exists()}, fromCache=${snapshot.metadata.isFromCache})"
                )
            }
        }
        Log.i(GLOBAL_STATS_LOG_TAG, "observeGlobalStatsOnce attached listener on ${docRef.path}")
        return { registration.remove() }
    }

    data class AnnouncementFetchResult(
        val items: List<AnnouncementItem>,
        val hadTransientError: Boolean,
        // Fix 71: ids of tombstoned docs in this batch — the caller purges
        // them from the phone's local stores, not just from the merged view.
        val deletedIds: List<String> = emptyList(),
        // Fix R5-A-P2-1 (Round 5): announcements scheduled for the future,
        // parsed from the SAME batch so the owner "Scheduled" list needs
        // no second fetch. The active list above filters them out.
        val futureItems: List<AnnouncementItem> = emptyList()
    )

    suspend fun fetchActiveAnnouncements(
        nowMillis: Long = System.currentTimeMillis()
    ): List<AnnouncementItem> {
        return fetchActiveAnnouncementsDetailed(nowMillis).items
    }

    suspend fun fetchActiveAnnouncementsDetailed(
        nowMillis: Long = System.currentTimeMillis()
    ): AnnouncementFetchResult {
        val currentUser = auth.currentUser
        if (currentUser == null) {
            Log.w(ANNOUNCEMENT_LOG_TAG, "list skipped: auth.currentUser is null")
            return AnnouncementFetchResult(emptyList(), hadTransientError = true)
        }

        runCatchingCancellable {
            withTimeoutOrNull(1_500L) {
                currentUser.getIdToken(false).await()
            }
        }

        // Query ONLY the configured named database (R.string.firestore_database_id); never hit non-existent (default) DB.
        return fetchAnnouncementsFromDb(
            db = firestore,
            dbLabel = "primary",
            nowMillis = nowMillis
        )
    }

    // Fix 317 (code 137, owner order 7 Dec 2026: build in VS Code):
    // the poll used to read the WHOLE announcements collection on every
    // refresh (collectionRef.get(Source.SERVER), no filter) — one billed
    // read per doc in the collection, ~14k reads/day across users. The
    // scan is now scoped to the two single-field queries below, run
    // concurrently and merged. Each is one field only, so no composite
    // index is needed, and the rules allow list to any signed-in user.
    // Why the scope loses nothing:
    // - Live + future docs all carry endAtMillis >= effectiveStart, so
    //   endAtMillis >= now returns every live doc AND every future
    //   (Scheduled) doc. Expired docs are the only ones dropped — and
    //   every consumer already drops them: the popup eligibility rejects
    //   expired, and the history merge (Fix 117/128) drops expired
    //   non-milestones, so an expired doc in the batch contributed
    //   nothing but a billed read. Milestones are local-only and never
    //   depend on a cloud doc.
    // - Tombstoned docs are the second query (deleted == true). They
    //   are bounded: the server poller hard-deletes tombstones older
    //   than 30 days, and deletes are rare — a handful of docs at most.
    //   The poll needs them so a phone that missed the delete push still
    //   purges its local copies (Fix 71/75).
    // - Docs without endAtMillis cannot exist from any writer: the app's
    //   toFirestoreMap has stamped endAtMillis since the first build,
    //   and the server seed scripts stamp it too. Round 16 Area C
    //   (P3-9): console-written docs carrying only a Timestamp
    //   endAt/end_at, and truthy-form tombstones, are covered by
    //   the widened queries in fetchScopedAnnouncementBatch.
    // A failure in EITHER query fails the whole fetch (coroutineScope
    // cancels the sibling and rethrows) so the retry wrapper retries —
    // a partial batch must never be treated as a complete poll.
    internal fun mergeAnnouncementSnapshotBatches(
        first: AnnouncementSnapshotBatch,
        second: AnnouncementSnapshotBatch
    ): AnnouncementSnapshotBatch {
        val seenIds = mutableSetOf<String>()
        val docs = (first.docs + second.docs).filter { (id, _) -> seenIds.add(id) }
        return AnnouncementSnapshotBatch(
            isFromCache = first.isFromCache || second.isFromCache,
            docs = docs
        )
    }

    // Round 16 Area C (P3-9): the scope must cover every doc
    // the PARSER accepts as live/tombstoned. The parser reads
    // endAt / end_at as Firestore Timestamps (console-written
    // docs) and deleted as any truthy form (1, "yes", ... —
    // isDeletedDocument fails closed), but the queries only
    // asked endAtMillis>=now and deleted==true: a live
    // timestamp-ended doc never arrived, and a truthy
    // tombstone never purged the local copy. Widened queries:
    // - endAtMillis >= now (app-written, as before)
    // - endAt / end_at >= Timestamp(now), fenced below the
    //   empty string so only Timestamp values match (Firestore
    //   orders number < timestamp < string; an unfenced
    //   >= Timestamp would also return every string value)
    // - deleted in the recognised truthy forms (whereIn)
    // A failure in ANY query fails the whole fetch, as before.
    //
    // Round 17 Area C (P3): the scope still missed docs the
    // parser accepts (parseTimestampAlias: Timestamp, number
    // in seconds OR millis, numeric/ISO string, {seconds}
    // map; isDeletedDocument: ANY truthy form). Firestore
    // orders null < bool < number < timestamp < string <
    // array < map, and comparisons cross types, so:
    // - endAtMillis >= nowMillis already returns every
    //   Timestamp/string/map endAtMillis (greater types) —
    //   only the SECONDS-form number (1.7e9 < nowMillis) was
    //   missed; a [nowSec, 1e10) range catches exactly it
    //   (millis values sit above the range, expired seconds
    //   below it).
    // - endAt / end_at as a NUMBER (seconds or millis) had
    //   no query at all; >= nowSec fenced below a Timestamp
    //   keeps it numeric-only (an unfenced >= number would
    //   return every Timestamp/string/map doc ever written,
    //   including expired app-written ones).
    // - endAt / end_at as string/map were fenced OUT by the
    //   < "" bound; >= "" returns exactly string/array/map.
    // - deleted: == true plus > true (every number/string/
    //   map form; the parser's isDeletedDocument decides —
    //   "false"/0 docs return too and are filtered there,
    //   bounded by how rare a deleted field is).
    // Residual, unqueryable: a doc with NO end field at all
    // parses open-ended (Long.MAX_VALUE) but no Firestore
    // query matches an absent field; every writer stamps an
    // end field, and the by-id fetch still reaches such a doc.
    //
    // Round 18 Area C (P3-2): open-ended-by-malformation was
    // also missed — endAtMillis/endAt/end_at = 0, negative,
    // true/false or explicit null all parse open-ended (the
    // alias parser falls back to Long.MAX_VALUE), but every
    // query above is lower-bounded in the future. Firestore
    // orders null < bool < number, so ONE <= 0 query per end
    // field catches exactly null/bool/non-positive values.
    // App-written docs (positive millis + Timestamp end)
    // never match it, so it adds no reads for them; a doc
    // whose OTHER end field is live returns twice, but such
    // a doc is malformed by construction and rare.
    //
    // Round 18 Area C (P3-10): a normal app-written doc IS
    // billed twice — endAtMillis >= now and endAt (Timestamp)
    // >= now both return it. That duplicate is unavoidable
    // while the parser accepts a doc carrying EITHER field
    // alone (console/seed docs): Firestore has no OR and no
    // anti-join, and an inequality on the second field
    // excludes docs where that field is absent — exactly
    // the single-field docs the second query exists for.
    // Dropping either query would lose live docs. The
    // writer keeps stamping both fields (the server poller
    // reads endAt), so the cost is bounded at 2 reads per
    // live doc per poll, deduped in mergeAnnouncement-
    // SnapshotBatches; every other query here is fenced so
    // it cannot also return a normal app-written doc.
    internal data class AnnouncementScopeQuery(
        val field: String,
        val lowerBound: Any? = null,
        val lowerExclusive: Boolean = false,
        val upperBoundExclusive: Any? = null,
        val equalTo: Any? = null,
        // Round 18 Area C (P3-2): <= bound for the
        // open-ended-by-malformation forms (null/bool/<=0).
        val upperBoundInclusive: Any? = null,
        // Round 19 Area C (P3-7): per-query read cap for the
        // scopes that never expire out of the query
        // (tombstones, malformed/open-ended ends). Null =
        // unbounded (the live scopes, which expire
        // naturally and must never miss a live doc).
        val limit: Long? = null
    )

    // Round 19 Area C (P3-7): cap for the never-expiring
    // scopes. Tombstones are hard-deleted by the poller
    // after 30 days and deletes are rare; malformed docs
    // are rarer still. 200 is far above either population
    // in practice, and bounds the per-poll quota cost if
    // they ever accumulate (a broken writer, a stuck
    // poller): before, every poll re-read ALL of them,
    // forever. Residual, documented: past the cap the
    // returned subset is Firestore's default order
    // (document id — an orderBy on updatedAt/deletedAtMillis
    // beside these filters would need a composite index
    // this project does not deploy), so a tombstone purge
    // or a malformed-but-live doc beyond the cap can be
    // missed until the population drops back under it.
    // The live scopes stay unbounded: missing a live
    // announcement is worse than the reads, and live docs
    // leave the scope when they expire.
    internal val ANNOUNCEMENT_SCOPE_QUERY_LIMIT = 200L

    internal fun announcementScopeQueries(
        nowMillis: Long,
        // Quota fix (28 Dec 2026): false = the normal
        // poll, only the two scopes every app-written
        // doc matches (live/future endAtMillis, deleted
        // tombstone). True = the full sweep below, run
        // at most once a day, which also catches the
        // console-written/malformed shapes. Default true
        // keeps the scope tests judging the full set.
        fullSweep: Boolean = true
    ): List<AnnouncementScopeQuery> {
        val nowTimestamp = Timestamp(java.util.Date(nowMillis))
        val nowSeconds = nowMillis / 1000L
        // Any Timestamp fences numbers from above (number <
        // timestamp in Firestore type order).
        val numericCeiling = Timestamp(java.util.Date(0L))
        return listOf(
            AnnouncementScopeQuery("endAtMillis", lowerBound = nowMillis),
            AnnouncementScopeQuery(
                "endAtMillis",
                lowerBound = nowSeconds,
                upperBoundExclusive = 10_000_000_000L
            ),
            AnnouncementScopeQuery(
                "endAt",
                lowerBound = nowTimestamp,
                upperBoundExclusive = ""
            ),
            AnnouncementScopeQuery(
                "end_at",
                lowerBound = nowTimestamp,
                upperBoundExclusive = ""
            ),
            AnnouncementScopeQuery(
                "endAt",
                lowerBound = nowSeconds,
                upperBoundExclusive = numericCeiling
            ),
            AnnouncementScopeQuery(
                "end_at",
                lowerBound = nowSeconds,
                upperBoundExclusive = numericCeiling
            ),
            // Round 19 Area C (P3-7): string/map ends never
            // expire out of this scope — capped.
            AnnouncementScopeQuery(
                "endAt", lowerBound = "",
                limit = ANNOUNCEMENT_SCOPE_QUERY_LIMIT
            ),
            AnnouncementScopeQuery(
                "end_at", lowerBound = "",
                limit = ANNOUNCEMENT_SCOPE_QUERY_LIMIT
            ),
            // Round 18 Area C (P3-2): open-ended malformed
            // ends (0 / negative / bool / explicit null).
            // Round 19 Area C (P3-7): capped, same reason.
            AnnouncementScopeQuery(
                "endAtMillis", upperBoundInclusive = 0L,
                limit = ANNOUNCEMENT_SCOPE_QUERY_LIMIT
            ),
            AnnouncementScopeQuery(
                "endAt", upperBoundInclusive = 0L,
                limit = ANNOUNCEMENT_SCOPE_QUERY_LIMIT
            ),
            AnnouncementScopeQuery(
                "end_at", upperBoundInclusive = 0L,
                limit = ANNOUNCEMENT_SCOPE_QUERY_LIMIT
            ),
            // Round 19 Area C (P3-7): tombstones capped —
            // only recent deletes need purging, and the
            // poller hard-deletes them after 30 days.
            AnnouncementScopeQuery(
                "deleted", equalTo = true,
                limit = ANNOUNCEMENT_SCOPE_QUERY_LIMIT
            ),
            AnnouncementScopeQuery(
                "deleted", lowerBound = true, lowerExclusive = true,
                limit = ANNOUNCEMENT_SCOPE_QUERY_LIMIT
            )
        ).let { all ->
            if (fullSweep) all else listOf(
                // Live + future app-written docs, and the
                // tombstone purge. Every other scope only
                // matches console/malformed shapes, which
                // the daily full sweep still catches; each
                // skipped query saves its minimum one
                // billed read on every poll.
                all.first { it.field == "endAtMillis" },
                all.first { it.field == "deleted" && it.equalTo == true }
            )
        }
    }

    private suspend fun fetchScopedAnnouncementBatch(
        collectionRef: CollectionReference,
        nowMillis: Long,
        fullSweep: Boolean,
        fetch: suspend (Query) -> QuerySnapshot
    ): AnnouncementSnapshotBatch = coroutineScope {
        val queries = announcementScopeQueries(nowMillis, fullSweep)
            .map { spec ->
            var query: Query = collectionRef
            if (spec.equalTo != null) {
                query = query.whereEqualTo(spec.field, spec.equalTo)
            }
            if (spec.lowerBound != null) {
                query = if (spec.lowerExclusive) {
                    query.whereGreaterThan(spec.field, spec.lowerBound)
                } else {
                    query.whereGreaterThanOrEqualTo(
                        spec.field, spec.lowerBound
                    )
                }
            }
            if (spec.upperBoundExclusive != null) {
                query = query.whereLessThan(
                    spec.field, spec.upperBoundExclusive
                )
            }
            if (spec.upperBoundInclusive != null) {
                query = query.whereLessThanOrEqualTo(
                    spec.field, spec.upperBoundInclusive
                )
            }
            if (spec.limit != null) {
                query = query.limit(spec.limit)
            }
            query
        }
        val snaps = queries.map { query -> async { fetch(query) } }
            .map { it.await() }
        snaps.map { snap ->
            AnnouncementSnapshotBatch(
                isFromCache = snap.metadata.isFromCache,
                docs = snap.documents.map { it.id to it.data }
            )
        }.reduce { acc, batch -> mergeAnnouncementSnapshotBatches(acc, batch) }
    }

    private suspend fun fetchAnnouncementsFromDb(
        db: FirebaseFirestore,
        dbLabel: String,
        nowMillis: Long
    ): AnnouncementFetchResult {
        val collectionRef = db.collection("announcements")
        // Quota fix (28 Dec 2026): one sweep decision for
        // the whole poll (server attempt + fallback use
        // the same scopes); stamp only on a successful
        // full sweep so a failed one retries next poll.
        val fullSweep = shouldRunAnnouncementFullSweep(
            lastFullSweepMillis = lastAnnouncementFullSweepMillis(),
            nowMillis = nowMillis
        )
        val result = fetchAnnouncementListWithTimeoutRetry(
            dbLabel = dbLabel,
            nowMillis = nowMillis,
            fetchServer = {
                fetchScopedAnnouncementBatch(
                    collectionRef, nowMillis, fullSweep
                ) { query ->
                    query.get(Source.SERVER).await()
                }
            },
            fetchDefault = {
                fetchScopedAnnouncementBatch(
                    collectionRef, nowMillis, fullSweep
                ) { query ->
                    query.get().await()
                }
            },
            onFinalFailure = { err ->
                handleFirestoreError(err, OperationType.LIST, collectionRef.path, auth)
            }
        )
        if (fullSweep && !result.hadTransientError) {
            stampAnnouncementFullSweep(nowMillis)
        }
        return result
    }

    internal data class AnnouncementSnapshotBatch(
        val isFromCache: Boolean,
        val docs: List<Pair<String, Map<String, Any?>?>>
    )

    internal data class AnnouncementSingleSnapshot(
        val exists: Boolean,
        val isFromCache: Boolean,
        val id: String,
        val data: Map<String, Any?>?
    )

    internal suspend fun fetchAnnouncementListWithTimeoutRetry(
        dbLabel: String = "primary",
        nowMillis: Long = System.currentTimeMillis(),
        timeoutMs: Long = ANNOUNCEMENT_FETCH_TIMEOUT_MS,
        backoffDelays: LongArray = longArrayOf(350L, 900L),
        refreshAuthToken: suspend () -> Unit = {
            runCatchingCancellable {
                withTimeoutOrNull(1_000L) {
                    auth.currentUser?.getIdToken(false)?.await()
                }
            }
        },
        fetchServer: suspend () -> AnnouncementSnapshotBatch,
        fetchDefault: suspend () -> AnnouncementSnapshotBatch,
        onFinalFailure: (Exception) -> Unit = {}
    ): AnnouncementFetchResult {
        var lastServerError: Exception? = null

        for (attempt in 0..backoffDelays.size) {
            try {
                val batch = withTimeoutOrNull(timeoutMs) {
                    fetchServer()
                }
                if (batch == null) {
                    lastServerError = TimeoutException(
                        "Timed out fetching active announcements ($dbLabel) after ${timeoutMs}ms (attempt ${attempt + 1})"
                    )
                    Log.w(
                        ANNOUNCEMENT_LOG_TAG,
                        "list($dbLabel) Timeout after ${timeoutMs}ms (attempt ${attempt + 1})"
                    )
                } else if (batch.isFromCache) {
                    lastServerError = IllegalStateException("Server query returned cached batch ($dbLabel)")
                    Log.w(
                        ANNOUNCEMENT_LOG_TAG,
                        "list($dbLabel) Rejected cached snapshot from server attempt ${attempt + 1}"
                    )
                } else {
                    val parsed = parseAndSortAnnouncementEntries(batch.docs, nowMillis)
                    Log.i(
                        ANNOUNCEMENT_LOG_TAG,
                        "list($dbLabel) Loaded count=${parsed.size} ids=${parsed.map { it.id }}"
                    )
                    return AnnouncementFetchResult(
                        items = parsed,
                        hadTransientError = false,
                        deletedIds = collectDeletedAnnouncementIds(batch.docs),
                        futureItems = parseFutureScheduledAnnouncementEntries(batch.docs, nowMillis)
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastServerError = e
                Log.w(
                    ANNOUNCEMENT_LOG_TAG,
                    "list($dbLabel) Failed attempt ${attempt + 1}: ${e::class.java.simpleName}: ${e.message}"
                )
            }
            if (attempt < backoffDelays.size) {
                delay(backoffDelays[attempt])
                refreshAuthToken()
            }
        }

        return try {
            val fallbackBatch = withTimeoutOrNull(timeoutMs) {
                fetchDefault()
            }
            when {
                fallbackBatch == null -> {
                    val timeoutErr = TimeoutException(
                        "Timed out reading default announcements ($dbLabel) after ${timeoutMs}ms"
                    )
                    Log.w(ANNOUNCEMENT_LOG_TAG, "list($dbLabel) Failed fallback: Timeout after ${timeoutMs}ms")
                    onFinalFailure(lastServerError ?: timeoutErr)
                    AnnouncementFetchResult(items = emptyList(), hadTransientError = true)
                }
                fallbackBatch.isFromCache -> {
                    // Never surface stale/deactivated cached docs when the live server read failed
                    Log.w(
                        ANNOUNCEMENT_LOG_TAG,
                        "list($dbLabel) Failed: rejected stale cache fallback (docs=${fallbackBatch.docs.size})"
                    )
                    onFinalFailure(
                        lastServerError ?: IllegalStateException("Announcements live read failed; cache fallback suppressed")
                    )
                    AnnouncementFetchResult(items = emptyList(), hadTransientError = true)
                }
                else -> {
                    val parsed = parseAndSortAnnouncementEntries(fallbackBatch.docs, nowMillis)
                    Log.i(
                        ANNOUNCEMENT_LOG_TAG,
                        "list($dbLabel) Loaded via default server source count=${parsed.size} ids=${parsed.map { it.id }}"
                    )
                    AnnouncementFetchResult(
                        items = parsed,
                        hadTransientError = false,
                        deletedIds = collectDeletedAnnouncementIds(fallbackBatch.docs),
                        futureItems = parseFutureScheduledAnnouncementEntries(fallbackBatch.docs, nowMillis)
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(
                ANNOUNCEMENT_LOG_TAG,
                "list($dbLabel) Failed: ${e::class.java.simpleName}: ${e.message}"
            )
            onFinalFailure(lastServerError ?: e)
            AnnouncementFetchResult(items = emptyList(), hadTransientError = true)
        }
    }

    // Fix 71: ids of tombstoned docs in a raw batch — the merge needs them
    // to purge local copies, not just hide them from the merged view.
    internal fun collectDeletedAnnouncementIds(
        entries: List<Pair<String, Map<String, Any?>?>>
    ): List<String> {
        return entries.mapNotNull { (docId, data) ->
            if (com.example.announcements.AnnouncementParser.isDeletedDocument(data)) docId else null
        }
    }

    internal fun parseAndSortAnnouncementEntries(
        entries: List<Pair<String, Map<String, Any?>?>>,
        nowMillis: Long
    ): List<AnnouncementItem> {
        // Fix 117 (Round 6 A-P3-1 + A-P3-2): the history list is a FULL
        // archive, not a live window (owner, 26 Nov 2026 — every
        // announcement visible to every user, new users see old ones too).
        // Paused and expired docs are therefore returned once they have
        // STARTED; only not-yet-due docs stay out (they live in
        // futureItems / the Scheduled list). The popup path is unaffected:
        // selectNextEligibleAnnouncement still applies isEligibleToShow,
        // which rejects paused, expired and future items.
        return entries
            .mapNotNull { (docId, data) ->
                AnnouncementParser.parseAnnouncementDocument(
                    id = docId,
                    data = data,
                    allowInactiveOrExpired = true
                )
            }
            .filter { item ->
                item.effectiveStartAtMillis <= nowMillis
            }
            .sortedWith(
                compareByDescending<AnnouncementItem> { it.priority }
                    .thenByDescending { it.effectiveStartAtMillis }
                    .thenBy { it.id }
            )
    }

    internal fun parseFutureScheduledAnnouncementEntries(
        entries: List<Pair<String, Map<String, Any?>?>>,
        nowMillis: Long
    ): List<AnnouncementItem> {
        return entries
            .mapNotNull { (docId, data) ->
                AnnouncementParser.parseAnnouncementDocument(
                    id = docId,
                    data = data,
                    // Fix R5-S-P3-3 (Round 5): paused future items must
                    // still appear in the owner Scheduled list (where they
                    // can be unpaused) — the active list above keeps
                    // filtering them out.
                    allowInactiveOrExpired = true
                )
            }
            .filter { item ->
                item.effectiveStartAtMillis > nowMillis && item.endAtMillis >= item.effectiveStartAtMillis
            }
    }

    // Fix R5-A-P3-1/S-P3-2 + A-P3-6 (Round 5): the marker clear is
    // version-aware now. The old code deleted any marker it found — if
    // the poller sent the edited version and wrote its marker between
    // the app's read and delete, the delete caused a duplicate re-push
    // (A-P3-1). The version comparison fixes that: a marker whose
    // pushSentVersion matches the doc's updatedAt is for the current
    // version and is left alone; a marker for an older version is
    // cleared so the correction re-pushes once. Markers without a
    // version (written before the poller change) keep the old behaviour.
    // DELETED means the doc was tombstoned while the edit was offline —
    // the edit is dead and the caller must say so (A-P3-6).
    internal enum class PushMarkerClearResult { CLEARED, NO_MARKER, FAILED, DELETED }

    /**
     * Round 19 Area C (P3-8): the pure marker-clear decision
     * for one doc snapshot, judged inside the transaction
     * below so the snapshot it decides on is the one the
     * delete commits against.
     * - Tombstone -> DELETED (the edit is dead).
     * - No marker field -> NO_MARKER.
     * - Marker version >= doc version -> NO_MARKER (this
     *   exact version was already pushed; clearing would
     *   duplicate it).
     * - Marker with NO version field at all (pre-version
     *   poller) -> CLEARED, the legacy behaviour.
     * - Marker whose version is present but malformed / 0,
     *   or a doc with no readable version: the marker
     *   cannot be proven older than the doc, so it is NOT
     *   cleared (NO_MARKER). The old code cleared it — if
     *   that marker was the current version's, everyone
     *   got a duplicate push. Not clearing at worst skips
     *   one re-push of an edit whose content still landed.
     * - Marker version < doc version -> CLEARED.
     */
    internal fun pushMarkerClearDecision(
        data: Map<String, Any?>?
    ): PushMarkerClearResult {
        if (data == null) return PushMarkerClearResult.NO_MARKER
        if (AnnouncementParser.isDeletedDocument(data)) {
            return PushMarkerClearResult.DELETED
        }
        // Round 18 Area C (P2-3): type-safe marker reads —
        // a present non-null marker field IS a marker
        // whatever its type, and versions parse through the
        // announcement timestamp parser.
        if (data["pushSentAtMillis"] == null) {
            return PushMarkerClearResult.NO_MARKER
        }
        if (!data.containsKey("pushSentVersion") ||
            data["pushSentVersion"] == null
        ) {
            return PushMarkerClearResult.CLEARED
        }
        val markerVersion = AnnouncementParser.parseTimestampMillis(
            data["pushSentVersion"], defaultMillis = 0L
        )
        val docVersion = AnnouncementParser.parseTimestampAlias(
            listOf(
                data["updatedAt"], data["updatedAtMillis"],
                data["updated_at"]
            ),
            defaultMillis = 0L
        )
        if (markerVersion <= 0L || docVersion <= 0L) {
            return PushMarkerClearResult.NO_MARKER
        }
        return if (markerVersion >= docVersion) {
            PushMarkerClearResult.NO_MARKER
        } else {
            PushMarkerClearResult.CLEARED
        }
    }

    // Round 9 Area C (P2-4): auth identity for announcement
    // writes. A publish/retry/delete captures the uid at entry
    // and re-checks it before/after every network step — an
    // account switch mid-flight used to finish the write
    // under the new account (pending owner stamped with B,
    // marker cleared as B, dispatch armed for B) or publish
    // A's pending work as B. On a switch the operation aborts
    // cleanly: local pending work stays stamped with its
    // owner and the retry loop finishes it when they return.
    private fun currentAuthUid(): String? =
        runCatching { auth.currentUser?.uid }.getOrNull()
            ?.takeIf { it.isNotBlank() }

    private fun authStillCurrent(expectedUid: String?): Boolean =
        expectedUid != null && currentAuthUid() == expectedUid

    /**
     * Round 19 Area C (P2-1): the retry first-publish gate
     * for the doc the exists-read found. A tombstone is
     * DELETED — the retry must not merge over it, must not
     * mark the item published, and must not resurrect it
     * (toFirestoreMap's alias deletes omit deleted /
     * deletedAtMillis, so a merge leaves the tombstone
     * standing and the announcement silently dead). No doc
     * is WRITE_NEW (stamp the version); a live doc is
     * WRITE_EXISTING (the timed-out first write landed —
     * no re-stamp, Fix 119).
     */
    internal enum class RetryFirstPublishGate {
        WRITE_NEW, WRITE_EXISTING, DELETED
    }

    internal fun retryFirstPublishGate(
        exists: Boolean,
        data: Map<String, Any?>?
    ): RetryFirstPublishGate = when {
        exists && AnnouncementParser.isDeletedDocument(data) ->
            RetryFirstPublishGate.DELETED
        exists -> RetryFirstPublishGate.WRITE_EXISTING
        else -> RetryFirstPublishGate.WRITE_NEW
    }

    /**
     * Round 20 Area C (P3-2): the retry first-publish
     * POST-WRITE judgement, twinning the direct publish
     * path's post-write deleted check. The exists-read
     * gate above cannot see a tombstone that lands
     * between that read and the merge write (TOCTOU), and
     * a FAILED exists-read fell back to write-and-stamp —
     * either way the merge landed on a deleted doc, the
     * item was marked published, its pending delete was
     * dropped, and the announcement silently died. Now
     * the retry re-reads the doc from the server after a
     * landed write and judges here:
     * - read failed / timed out -> STILL_PENDING: the
     *   write may have landed, but published is not
     *   claimed on a guess; the item keeps its pending
     *   flags and the next retry's exists-read re-judges
     *   (a landed doc rewrites without re-stamping).
     * - doc gone or tombstoned -> DELETED: a successful
     *   merge set guarantees the doc existed at the
     *   write, so absence at the re-read is a delete
     *   (tombstone since hard-deleted included) — never
     *   marked published, dead local copy dropped, exactly
     *   like the exists-read gate.
     * - live doc -> PUBLISHED.
     */
    internal enum class RetryPostWriteOutcome {
        PUBLISHED, DELETED, STILL_PENDING
    }

    internal fun retryPostWriteOutcome(
        readSucceeded: Boolean,
        exists: Boolean,
        data: Map<String, Any?>?
    ): RetryPostWriteOutcome = when {
        !readSucceeded -> RetryPostWriteOutcome.STILL_PENDING
        !exists -> RetryPostWriteOutcome.DELETED
        AnnouncementParser.isDeletedDocument(data) ->
            RetryPostWriteOutcome.DELETED
        else -> RetryPostWriteOutcome.PUBLISHED
    }

    private suspend fun clearPushMarkerIfPresent(
        announcementId: String,
        expectedUid: String? = null
    ): PushMarkerClearResult {
        // Round 9 Area C (P2-4): no network step under a
        // different account than the one that started the write.
        if (expectedUid != null && !authStillCurrent(expectedUid)) {
            return PushMarkerClearResult.FAILED
        }
        // Round 19 Area C (P3-8): read-decide-delete in ONE
        // transaction. The old read-then-merge-delete raced
        // the poller: a fresh marker (the edited version
        // pushed, marker written) landing between the read
        // and the delete was deleted by the stale decision,
        // and the poller pushed the same version again to
        // everyone. Inside a transaction the decision
        // re-runs on the freshest doc — contention retries
        // the function, the fresh marker's version compares
        // >= the doc version, and it is left alone. The
        // decision itself (incl. malformed-version handling)
        // is pushMarkerClearDecision above.
        val docRef = firestore.collection("announcements")
            .document(announcementId)
        val result = runCatchingCancellable {
            withTimeoutOrNull(4_000L) {
                firestore.runTransaction { transaction ->
                    val snap = transaction.get(docRef)
                    if (!snap.exists()) {
                        PushMarkerClearResult.NO_MARKER
                    } else {
                        when (val decision =
                            pushMarkerClearDecision(snap.data)) {
                            PushMarkerClearResult.CLEARED -> {
                                transaction.update(
                                    docRef,
                                    "pushSentAtMillis",
                                    FieldValue.delete()
                                )
                                decision
                            }
                            else -> decision
                        }
                    }
                }.await()
            }
        }.getOrNull()
        if (result == null) {
            Log.i(
                ANNOUNCEMENT_LOG_TAG,
                "edit re-push marker clear failed for " +
                    "$announcementId, will retry"
            )
            return PushMarkerClearResult.FAILED
        }
        return result
    }

    suspend fun scheduleOrPublishAnnouncement(
        context: Context,
        item: AnnouncementItem,
        nowMillis: Long = System.currentTimeMillis()
    ): Result<AnnouncementItem> = announcementWriteMutex.withLock {
        scheduleOrPublishAnnouncementLocked(context, item, nowMillis)
    }

    private suspend fun scheduleOrPublishAnnouncementLocked(
        context: Context,
        item: AnnouncementItem,
        nowMillis: Long
    ): Result<AnnouncementItem> {
        val appContext = context.applicationContext
        // Round 9 Area C (P2-4): capture the author uid at
        // entry; every network step below re-checks it.
        val startUid = currentAuthUid()
        // Round 6 Area A P1: no announcement write during
        // account deletion (it would land after the delete's
        // announcement tombstone sweep).
        auth.currentUser?.uid?.let { uid ->
            if (com.example.widget.WidgetAndFloatingBridge
                    .isDeletionInProgress(appContext, uid)
            ) {
                return Result.failure(
                    IllegalStateException("Account deletion in progress — please wait.")
                )
            }
        }
        // Fix 118 (Round 6 S6-P3-1): stamp the author so the announcement
        // can be attributed to its owner later (delete-account cleanup).
        // The publish path is the only cloud writer, so every stamped doc
        // went through here; an edit keeps the original author.
        val authoredItem = item.copy(
            authorEmail = item.authorEmail.ifBlank { auth.currentUser?.email.orEmpty() },
            // Round 9 Area C (P2-3): stamp a provisional local
            // version at birth. The form never stamped
            // updatedAt, so every production pending copy
            // carried version 0 and every version compare
            // against a cloud pause/edit was meaningless (the
            // pause always won and clobbered the pending
            // unpause/edit). The stamp is local-only —
            // toFirestoreMap stamps updatedAt from the server —
            // and the next cloud fetch replaces it with the
            // real server version.
            updatedAtMillis = maxOf(item.updatedAtMillis, nowMillis)
        )
        // Round 4 Area C (P1): snapshot of the stored copy before
        // the cloud write. An edit/pause/delete landing locally
        // while the write is in flight must survive the outcome
        // save below (see saveAnnouncementIfStoreUnchanged).
        val storeBaseline = com.example.announcements.AnnouncementScheduleStore
            .getAnnouncementById(appContext, authoredItem.id)
        val isOnline = com.example.sync.NetworkMonitor.isCurrentlyOnline(appContext) || com.example.sync.NetworkMonitor.hasNetworkConnection(appContext)
        // Round 9 Area C (P2-4): no cloud write signed out or
        // under a different account than the author. The item
        // is still saved locally below as pending work stamped
        // with its owner, and the call reports failure.
        val authReadyForWrite = authStillCurrent(startUid)
        val cloudWrite = if (isOnline && authReadyForWrite) {
            // P3-11: cancellation is not a failed write.
            runCatchingCancellable {
                withTimeoutOrNull(4_000L) {
                    // Fix R2-A-P3-2: merge, not a full set — an edit of an
                    // existing announcement must NOT wipe the server-side
                    // markers (pushSentAtMillis, pushDeleteSentAtMillis),
                    // or the poller would re-push it to everyone as if new.
                    // For a fresh doc merge == set.
                    firestore.collection("announcements")
                        .document(authoredItem.id)
                        .set(authoredItem.toFirestoreMap(nowMillis), SetOptions.merge())
                        .await()
                    Unit
                }
            }.onFailure { err ->
                Log.i(
                    ANNOUNCEMENT_LOG_TAG,
                    "cloud write failed: ${err.message}"
                )
            }
        } else {
            Result.success(null)
        }
        val success = isOnline && authReadyForWrite &&
            cloudWrite.isSuccess && cloudWrite.getOrNull() != null
        // Round 9 Area C (P2-4): account switch mid-flight —
        // the write may have landed under the author, but no
        // further network step, dispatch or success report
        // happens under the new account.
        val accountSwitched = !authStillCurrent(startUid)
        // Fix R4-A-P2-1 (Round 4): the re-push decision is made AFTER the
        // write, from a server-source read — never before it. The old
        // pre-read had three holes: it never ran offline (so an offline
        // edit of a pushed announcement never re-pushed — the retry loop
        // preserves the marker), it used a default-source get that could
        // return a stale cached doc, and a poller push landing between the
        // pre-read and the write defeated it. The post-write read sees the
        // marker in all three cases. needsRepush is set by the edit dialog
        // (existingItem != null); a fresh create never carries it, so a
        // timed-out first create can never be wrongly re-pushed. If the
        // read/clear fails the flag stays on the saved item and the retry
        // loop tries again — the failure is no longer silent (R4-A-P3-3).
        var resolvedNeedsRepush = authoredItem.needsRepush
        var editOfDeletedDoc = false
        if (success && authoredItem.needsRepush) {
            when (clearPushMarkerIfPresent(authoredItem.id, startUid)) {
                PushMarkerClearResult.CLEARED, PushMarkerClearResult.NO_MARKER -> resolvedNeedsRepush = false
                PushMarkerClearResult.FAILED -> resolvedNeedsRepush = true
                // Fix R5-A-P3-6 (Round 5): the doc was deleted while the
                // edit was offline — the edit can never land.
                PushMarkerClearResult.DELETED -> editOfDeletedDoc = true
            }
        } else if (success) {
            // Round 19 Area C (P2-1): a FIRST publish over a
            // tombstone (id reused after a delete, or the
            // delete landed while this create was offline)
            // merge-writes the content but never clears
            // deleted:true — the alias-delete list in
            // toFirestoreMap deliberately omits deleted /
            // deletedAtMillis, so the announcement stays
            // deleted. The old code checked the tombstone
            // only on the needsRepush arm, marked this
            // published, dispatched it locally, and it
            // silently never reached anyone. Read the doc
            // back from the server: deleted means NOT
            // published and the failure surfaces below
            // ("This announcement was deleted"), exactly like
            // the edit arm. The tombstone is never
            // resurrected. An unreadable doc keeps the item
            // pending (needsRepush) so the retry loop's
            // marker check re-judges it instead of guessing.
            val deletedCheck = runCatchingCancellable {
                withTimeoutOrNull(4_000L) {
                    firestore.collection("announcements")
                        .document(authoredItem.id)
                        .get(Source.SERVER).await()
                }
            }.getOrNull()
            when {
                deletedCheck == null -> resolvedNeedsRepush = true
                deletedCheck.exists() &&
                    AnnouncementParser.isDeletedDocument(
                        deletedCheck.data
                    ) -> editOfDeletedDoc = true
            }
        }
        // Round 8 Area C (P2): stamp the pending owner at birth —
        // an unpublished / re-push-owed item belongs to the
        // signed-in author; a fully published one carries none.
        val finalItem = authoredItem.copy(
            // Round 19 Area C (P2-1): over a tombstone the
            // write landed on a deleted doc — that is not
            // published, whatever the merge returned.
            cloudPublished = success && !editOfDeletedDoc,
            needsRepush = resolvedNeedsRepush,
            pendingOwnerUserId = if (!success || editOfDeletedDoc ||
                resolvedNeedsRepush
            ) {
                // Round 9 Area C (P2-4): the AUTHOR captured at
                // entry, never whoever is signed in at the end
                // (a mid-flight switch stamped A's pending work
                // with B's uid).
                startUid ?: authoredItem.pendingOwnerUserId
            } else {
                ""
            }
        )
        // Round 4 Area C (P1): apply the outcome only if the store
        // still holds the baseline. A concurrent edit/pause is
        // preserved exactly (its own flags drive its cloud write);
        // a concurrent delete stays deleted — the snapshot is not
        // resurrected or dispatched.
        val preservedItem = com.example.announcements.AnnouncementScheduleStore
            .saveAnnouncementIfStoreUnchanged(appContext, storeBaseline, finalItem)
        val storeChangedConcurrently = preservedItem != finalItem
        // Round 6 Area C (P1): a successful publish is newer intent
        // than any queued pending delete for the same id (delete
        // failed, then the owner edited/re-published it) — drop the
        // queued delete, or the retry replay tombstones the freshly
        // published announcement. Only on an uncontested outcome: a
        // concurrent local change (edit/pause/delete during the
        // write) keeps its own intent — a concurrent delete's queued
        // replay must survive, and a concurrent pending edit makes
        // the replay drop the delete itself. An edit of a deleted
        // doc published nothing, so its delete stands too.
        if (success && !editOfDeletedDoc && !storeChangedConcurrently) {
            com.example.announcements.AnnouncementScheduleStore
                .removePendingDelete(appContext, authoredItem.id)
        }
        if (storeChangedConcurrently) {
            Log.i(
                ANNOUNCEMENT_LOG_TAG,
                "publish outcome preserved concurrent local change: ${item.id}"
            )
            if (preservedItem == null) {
                com.example.announcements.AnnouncementScheduledDispatcher
                    .cancelAlarmOnly(appContext, item.id)
            }
        } else if (editOfDeletedDoc) {
            // Fix R5-A-P3-6: the doc is deleted — cancel any alarm for
            // the stale edit instead of scheduling it.
            com.example.announcements.AnnouncementScheduledDispatcher.cancelScheduledAnnouncement(
                appContext, item.id
            )
        } else if (accountSwitched) {
            // Round 9 Area C (P2-4): never arm/dispatch under
            // the new account; the author's return reschedules.
            Log.i(
                ANNOUNCEMENT_LOG_TAG,
                "publish aborted after account switch: ${item.id}"
            )
        } else {
            com.example.announcements.AnnouncementScheduledDispatcher.scheduleOrDispatchAnnouncement(
                context = appContext,
                item = finalItem,
                nowMillis = nowMillis
            )
        }
        // A-P3-3: the old code always returned Result.success, so a failed
        // cloud write was invisible to callers. Online + write failed is now
        // a real failure (timeout = null result, like the delete path). The
        // item is still saved locally with cloudPublished=false and the
        // 5-minute retry loop picks it up. Offline stays success: no write
        // was attempted.
        // NOTE: the Unit above matters — Task<Void>.await() returns null, so
        // without it getOrNull() is null even on success and cloudPublished
        // was ALWAYS false (owner always saw "Saved on this phone", the
        // pending count never cleared, and every announcement was re-written
        // every 5 minutes forever). The delete path already knew this.
        if (isOnline && !success) {
            val err = cloudWrite.exceptionOrNull()
                ?: TimeoutException("Cloud write timed out after 4000ms")
            return Result.failure(err)
        }
        // Fix R5-A-P3-6 (Round 5): editing a tombstoned doc used to report
        // success while the doc stayed deleted — the merge write preserves
        // deleted: true. Fail visibly instead.
        if (editOfDeletedDoc && !storeChangedConcurrently) {
            return Result.failure(IllegalStateException("This announcement was deleted"))
        }
        // Round 9 Area C (P2-4): switched/signed-out mid-flight
        // (or at entry) — the item is saved locally as the
        // author's pending work above; report failure so no
        // caller treats it as sent under the new account.
        if (accountSwitched) {
            return Result.failure(
                IllegalStateException("Account changed during announcement publish")
            )
        }
        // Round 4 Area C (P1): report the preserved concurrent
        // copy, not the stale snapshot, when one won.
        return Result.success(preservedItem ?: finalItem)
    }

    suspend fun retryPendingAnnouncementCloudWrites(
        context: Context,
        nowMillis: Long = System.currentTimeMillis()
    ): List<AnnouncementItem> = announcementWriteMutex.withLock {
        retryPendingAnnouncementCloudWritesLocked(context, nowMillis)
    }

    private suspend fun retryPendingAnnouncementCloudWritesLocked(
        context: Context,
        nowMillis: Long
    ): List<AnnouncementItem> {
        val appContext = context.applicationContext
        if (com.example.widget.WidgetAndFloatingBridge
                .isDeletionInProgress(appContext)
        ) {
            return emptyList()
        }
        val all = com.example.announcements.AnnouncementScheduleStore.getAllAnnouncements(appContext)
        // Fix 166 (Round 10 L4-P2-2): items whose window ended while they
        // were still unpublished are NO LONGER dropped from the store.
        // The old code removed them here, so a scheduled announcement
        // created offline whose window passed before the phone came back
        // online silently never reached anyone — not even the cloud
        // archive / Messages History. They stay pending below and
        // publish late (the poller skips expired docs, so no late push
        // goes out — but every user still sees the announcement in
        // history, and Settings records that its time passed offline).
        // The returned list is now only the window-passed items that are
        // STILL unpublished after this attempt (offline, or the write
        // failed) — the callers' "Could not send — announcement
        // expired" toast keeps its meaning for those.
        val windowPassedUnpublished = all.filter { !it.cloudPublished && nowMillis > it.endAtMillis }
        // Round 7 Area C (P2): pending announcement work belongs
        // to the account that created it. Signed out, the retry
        // only burned failed writes; after an account switch it
        // would publish (or replay deletes for) the previous
        // owner's announcements under the new account. No signed-in
        // user, or a pending-owner stamp naming someone else, and
        // the queue waits for its owner to return.
        val retryUid = runCatching { auth.currentUser?.uid }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: return emptyList()
        // Account switch that reached the retry before any
        // dispatcher entry point: clear the previous account's
        // dispatchable copies rather than adopting them by stamp.
        // The clear stamps preserved pending work with its owner,
        // so the pending-owner check runs after it.
        val storeOwner = com.example.announcements.AnnouncementScheduleStore
            .storeOwnerUserId(appContext)
        if (storeOwner != null && storeOwner != retryUid) {
            com.example.announcements.AnnouncementScheduledDispatcher
                .clearScheduledAnnouncementsForSignOut(appContext)
        }
        // Round 8 Area C (P2): partition per item, not per store.
        // The Round 7 whole-queue block meant A's preserved
        // pending work also blocked B's own pending work (and
        // B's work, created under A's stamp, published under A
        // when A returned). Each item/delete now carries its
        // owner; only this account's work retries, the rest
        // waits for its owner. stampStoreOwner adopts unstamped
        // legacy work only when no other account's work is
        // preserved.
        com.example.announcements.AnnouncementScheduleStore
            .stampStoreOwner(appContext, retryUid)
        // Round 39 Area C (F2): read the legacy pending
        // owner AFTER stamping. The pre-stamp read was
        // null exactly in the corrupt-store case, so
        // the partition below treated the previous
        // account's unstamped work as this account's
        // (pendingOwnerOf null) and replayed/published
        // it under the wrong uid even though adoption
        // was blocked. The post-stamp stamp (this uid,
        // the previous owner, or the corrupt sentinel)
        // is the partition truth.
        val legacyPendingOwner = com.example.announcements.AnnouncementScheduleStore
            .pendingOwnerUserId(appContext)
        // Only THIS account's window-passed items are reported —
        // another account's preserved work must not toast here.
        val ownWindowPassedUnpublished = windowPassedUnpublished.filter { item ->
            com.example.announcements.AnnouncementScheduleStore
                .pendingOwnerOf(item, legacyPendingOwner)
                .let { it == null || it == retryUid }
        }
        val isOnline = com.example.sync.NetworkMonitor.isCurrentlyOnline(appContext) || com.example.sync.NetworkMonitor.hasNetworkConnection(appContext)
        if (!isOnline) return ownWindowPassedUnpublished
        // Fix 166 (Round 10 L4-P2-2): the pending filter no longer
        // requires nowMillis <= endAtMillis — a past-start item (its
        // window started, or even ended, while offline) is still
        // published on retry instead of being dropped for starting late.
        // Round 5 Area C (P1): replay pending deletes BEFORE the
        // pending-writes early return below. The replay used to sit
        // after the write loop, so a phone whose only queued work was
        // a failed delete (no pending writes — the common case, the
        // item is already gone locally) returned here every retry and
        // the delete NEVER replayed: the announcement stayed live in
        // the cloud forever while Settings showed nothing pending.
        replayPendingAnnouncementDeletes(appContext, retryUid, legacyPendingOwner)
        // Re-read after stampStoreOwner's legacy adoption so the
        // snapshot equality check in the loop compares like with
        // like. Partition: only this account's pending items.
        val pending = com.example.announcements.AnnouncementScheduleStore
            .getAllAnnouncements(appContext)
            .filter { item ->
                item.isPendingWork &&
                    com.example.announcements.AnnouncementScheduleStore
                        .pendingOwnerOf(item, legacyPendingOwner)
                        .let { it == null || it == retryUid }
            }
        if (pending.isEmpty()) return ownWindowPassedUnpublished
        // Fix R4-A-P2-1 (Round 4): items flagged needsRepush are retried
        // too, even when already published — that is how an offline edit's
        // marker clear gets its second chance (the publish path could not
        // read the marker while offline, and a failed clear leaves the
        // flag on the saved item).
        for (item in pending) {
            // Round 18 Area C (P2-3): per-item failure
            // isolation — one item throwing (a malformed
            // cloud field, a store glitch) used to kill the
            // whole pass, so every retry died at the same
            // item and the queue behind it starved forever.
            // The failed item keeps its pending flags and
            // retries next pass; the rest proceed now.
            try {
                // Round 9 Area C (P2-4): account switch mid-retry
                // aborts the whole pass — the remaining queue is
                // the previous account's work and waits for them.
                if (!authStillCurrent(retryUid)) {
                    Log.i(ANNOUNCEMENT_LOG_TAG, "retry aborted after account switch")
                    break
                }
                // Round 4 Area C (P1): the pending list is a snapshot —
                // an item edited/paused/deleted since it was taken must
                // not be written to the cloud from the stale copy. Its
                // current copy carries its own pending flags for the
                // next pass.
                if (com.example.announcements.AnnouncementScheduleStore
                        .getAnnouncementById(appContext, item.id) != item
                ) {
                    Log.i(ANNOUNCEMENT_LOG_TAG, "retry skipped concurrently changed item: ${item.id}")
                    continue
                }
                var published = item.cloudPublished
                // Round 19 Area C (P2-1): set when the retry
                // first-publish meets a tombstone (below) —
                // the same dead-end the edit arm reports.
                var retryOverTombstone = false
                if (!published) {
                    // Fix 119 (Round 7 A-P2-4): the first write may have
                    // landed server-side while the await timed out — re-stamping
                    // updatedAt would mint a spurious "new version" and the
                    // poller + popup would re-push / re-show identical content.
                    // If the doc already exists, re-write WITHOUT stamping so
                    // the landed version stands; stamp only a genuinely new
                    // doc. A failed read falls back to stamping (old behaviour).
                    val existingSnap = runCatchingCancellable {
                        withTimeoutOrNull(4_000L) {
                            firestore.collection("announcements").document(item.id)
                                .get(Source.SERVER).await()
                        }
                    }.getOrNull()
                    val alreadyExists = existingSnap?.exists() == true
                    // Round 19 Area C (P2-1): the exists-read
                    // is also the tombstone check. A first
                    // publish (needsRepush=false) over a
                    // tombstone used to merge, mark published
                    // and silently die — the deleted check
                    // only ran on the needsRepush arm below.
                    // Now the write is skipped entirely, the
                    // item is NOT marked published, and the
                    // dead local copy is dropped below with a
                    // log, exactly like an edit of a deleted
                    // doc. A FAILED exists-read (existingSnap
                    // null) still writes-and-stamps, but Round
                    // 20 Area C (P3-2) adds the post-write
                    // deleted check below as its backstop —
                    // and for a tombstone landing between
                    // this read and the write (TOCTOU).
                    retryOverTombstone =
                        retryFirstPublishGate(
                            alreadyExists, existingSnap?.data
                        ) == RetryFirstPublishGate.DELETED
                    // Fix 146 (Round 9 L4-P1-2): stamp the version when the
                    // item carries an offline edit (needsRepush). Fix 119's
                    // no-re-stamp rule stays for a plain timed-out first
                    // write (needsRepush=false) — re-stamping that would mint
                    // a spurious "new version" and re-push identical content.
                    // But an EDIT changes the content: without a new
                    // updatedAt the edited title/body land while the version
                    // never advances, so the poller's version compare never
                    // re-pushes and users keep seeing the old text.
                    // Round 9 Area C (P2-4): re-check after the
                    // exists-read, before the write itself.
                    val cloudWrite = if (retryOverTombstone) {
                        // No write over a tombstone — see above.
                        Result.failure<Unit?>(
                            IllegalStateException(
                                "This announcement was deleted"
                            )
                        )
                    } else if (!authStillCurrent(retryUid)) {
                        Result.failure<Unit?>(
                            IllegalStateException("Account changed during announcement retry")
                        )
                    } else runCatchingCancellable {
                        withTimeoutOrNull(4_000L) {
                            // Fix R3-A-P2-2 (Round 3): merge, not a plain set — the
                            // publish path (Fix 81) uses merge precisely so a write
                            // cannot wipe server-side markers. A plain set here
                            // deleted pushSentAtMillis (timed-out first write that
                            // had actually landed) so the poller re-pushed, and
                            // could delete a tombstone the same way.
                            firestore.collection("announcements")
                                .document(item.id)
                                .set(item.toFirestoreMap(nowMillis, stampUpdatedAt = !alreadyExists || item.needsRepush), SetOptions.merge())
                                .await()
                            // A-P3-3: Task<Void>.await() returns null — without this
                            // Unit the check below was always false, so retries never
                            // marked items published and re-wrote them every 5 min.
                            Unit
                        }
                    }
                    published = cloudWrite.isSuccess && cloudWrite.getOrNull() != null
                    if (published) {
                        // Round 20 Area C (P3-2): post-write
                        // deleted check, the direct path's
                        // twin. A tombstone landing between
                        // the exists-read and this merge (or
                        // hidden by a failed exists-read)
                        // left the item marked published over
                        // a dead doc. Re-read from the server
                        // and judge before anything below
                        // (missed-window record, marker clear,
                        // outcome save, pending-delete drop)
                        // treats it as published. An account
                        // switch skips the read and keeps the
                        // item pending for its owner.
                        val postSnap = if (!authStillCurrent(retryUid)) {
                            null
                        } else {
                            runCatchingCancellable {
                                withTimeoutOrNull(4_000L) {
                                    firestore.collection("announcements")
                                        .document(item.id)
                                        .get(Source.SERVER).await()
                                }
                            }.getOrNull()
                        }
                        when (retryPostWriteOutcome(
                            readSucceeded = postSnap != null,
                            exists = postSnap?.exists() == true,
                            data = postSnap?.data
                        )) {
                            RetryPostWriteOutcome.PUBLISHED ->
                                Log.i(ANNOUNCEMENT_LOG_TAG, "pending announcement published on retry: ${item.id}")
                            RetryPostWriteOutcome.DELETED -> {
                                published = false
                                retryOverTombstone = true
                                Log.i(ANNOUNCEMENT_LOG_TAG, "retry write landed over a deleted doc, not published: ${item.id}")
                            }
                            RetryPostWriteOutcome.STILL_PENDING -> {
                                published = false
                                Log.i(ANNOUNCEMENT_LOG_TAG, "retry post-write check unreadable, item stays pending: ${item.id}")
                            }
                        }
                    }
                }
                // Fix 166 (Round 10 L4-P2-2): this item was still unpublished
                // when its window ended — it just published late. Record it
                // so Settings can tell the owner its scheduled time passed
                // while offline (the push itself never went out — the poller
                // skips expired docs — but the cloud doc now reaches
                // Messages History). Only a first publish counts: a late
                // re-push of an already-published edit is not a missed
                // scheduled time.
                if (!item.cloudPublished && published && nowMillis > item.endAtMillis) {
                    recordMissedWindowAnnouncement(appContext, item.id)
                }
                var stillNeedsRepush = item.needsRepush
                var editOfDeletedDoc = retryOverTombstone
                if (published && stillNeedsRepush) {
                    when (clearPushMarkerIfPresent(item.id, retryUid)) {
                        PushMarkerClearResult.CLEARED, PushMarkerClearResult.NO_MARKER -> {
                            stillNeedsRepush = false
                            Log.i(ANNOUNCEMENT_LOG_TAG, "pending edit re-push marker cleared on retry: ${item.id}")
                        }
                        PushMarkerClearResult.FAILED -> stillNeedsRepush = true
                        PushMarkerClearResult.DELETED -> editOfDeletedDoc = true
                    }
                }
                if (editOfDeletedDoc) {
                    // Fix R5-A-P3-6 (Round 5): the doc was deleted while the
                    // edit was offline — the edit is dead; drop the stale
                    // local copy instead of retrying it forever.
                    // Round 4 Area C (P1): only when the stored copy is
                    // still this snapshot — a concurrent edit/pause
                    // made during the retry write is preserved and
                    // judged by its own path, not deleted here.
                    val removed = com.example.announcements.AnnouncementScheduleStore
                        .removeAnnouncementIfStoreUnchanged(appContext, item)
                    if (removed) {
                        com.example.announcements.AnnouncementScheduledDispatcher
                            .cancelAlarmOnly(appContext, item.id)
                    }
                    Log.i(ANNOUNCEMENT_LOG_TAG, "pending announcement over a deleted doc dropped on retry (not published): ${item.id} removed=$removed")
                } else if (published != item.cloudPublished || stillNeedsRepush != item.needsRepush) {
                    // Round 4 Area C (P1): version-checked outcome save
                    // — a concurrent edit/pause/delete during the retry
                    // write wins over this snapshot's flags.
                    val updatedItem = item.copy(
                        cloudPublished = published,
                        needsRepush = stillNeedsRepush,
                        // Round 9 Area C (P2-3): a landed edit gets a
                        // provisional version if it somehow has none
                        // (legacy pending copy) so version compares
                        // work from here on. A plain first publish
                        // keeps version 0 — stamping it could defeat
                        // the bare dispatched guard and re-post.
                        updatedAtMillis = if (published && item.needsRepush) {
                            maxOf(item.updatedAtMillis, nowMillis)
                        } else {
                            item.updatedAtMillis
                        },
                        // Round 8 Area C (P2): owner stamp lives only
                        // while work is still pending.
                        pendingOwnerUserId = if (!published || stillNeedsRepush) {
                            item.pendingOwnerUserId.ifBlank { retryUid }
                        } else {
                            ""
                        }
                    )
                    val preserved = com.example.announcements.AnnouncementScheduleStore
                        .saveAnnouncementIfStoreUnchanged(appContext, item, updatedItem)
                    if (preserved != updatedItem) {
                        Log.i(ANNOUNCEMENT_LOG_TAG, "retry outcome preserved concurrent local change: ${item.id}")
                    } else if (published && !stillNeedsRepush) {
                        // Round 6 Area C (P1): the retry publish landed —
                        // same rule as the direct publish path, a queued
                        // pending delete for this id is superseded and
                        // must not tombstone it on a later replay.
                        com.example.announcements.AnnouncementScheduleStore
                            .removePendingDelete(appContext, item.id)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(
                    ANNOUNCEMENT_LOG_TAG,
                    "retry item failed, queue continues: " +
                        "${item.id}: ${e.message}"
                )
            }
        }
        // Fix 166 (Round 10 L4-P2-2): return only what is STILL
        // unpublished after this attempt — the window-passed items that
        // published late above are done (recorded for Settings), and
        // nothing is dropped from the store any more.
        return com.example.announcements.AnnouncementScheduleStore
            .getAllAnnouncements(appContext)
            .filter { item ->
                !item.cloudPublished && nowMillis > item.endAtMillis &&
                    com.example.announcements.AnnouncementScheduleStore
                        .pendingOwnerOf(item, legacyPendingOwner)
                        .let { it == null || it == retryUid }
            }
    }

    // Fix R5-A-P3-2 (Round 5): replay owner deletes that failed
    // (offline / timed out) — without this queue a failed delete left
    // the announcement live in the cloud with only a toast as
    // evidence. A success removes the id; a failure leaves it for
    // the next retry. Round 5 Area C (P1): called before the
    // pending-writes early return in the retry loop (see there).
    private suspend fun replayPendingAnnouncementDeletes(
        appContext: Context,
        retryUid: String,
        legacyPendingOwner: String?
    ) {
        val pendingDeletes = com.example.announcements.AnnouncementScheduleStore.getPendingDeletes(appContext)
        val deleteOwners = com.example.announcements.AnnouncementScheduleStore
            .getPendingDeleteOwners(appContext)
        for (deleteId in pendingDeletes) {
            // Round 8 Area C (P2): only this account's queued
            // deletes replay — another account's delete stays
            // queued for its owner instead of tombstoning under
            // this account (or blocking this account's queue).
            val deleteOwner = deleteOwners[deleteId] ?: legacyPendingOwner
            if (deleteOwner != null && deleteOwner != retryUid) continue
            // Round 4 Area C (P1): a pending local edit now holding
            // this id is newer intent than the queued delete —
            // replaying the tombstone would delete the edit's doc
            // under it. Drop the queued delete; the edit publishes
            // on its own path.
            val currentCopy = com.example.announcements.AnnouncementScheduleStore
                .getAnnouncementById(appContext, deleteId)
            if (currentCopy != null && currentCopy.isPendingWork) {
                // Round 8 Area C (P2): another account's pending
                // edit is not this delete's to drop or tombstone —
                // leave both queued for their owners.
                val editOwner = com.example.announcements.AnnouncementScheduleStore
                    .pendingOwnerOf(currentCopy, legacyPendingOwner)
                if (editOwner != null && editOwner != retryUid) continue
                com.example.announcements.AnnouncementScheduleStore
                    .removePendingDelete(appContext, deleteId)
                Log.i(ANNOUNCEMENT_LOG_TAG, "pending delete dropped for concurrent edit: $deleteId")
                continue
            }
            // Round 9 Area C (P2-4): no tombstone write under a
            // different account than the queue owner.
            if (!authStillCurrent(retryUid)) return
            val deleted = writeAnnouncementTombstone(deleteId).isSuccess
            if (deleted) {
                com.example.announcements.AnnouncementScheduleStore.removePendingDelete(appContext, deleteId)
                // Round 6 Area C (P1): the cloud tombstone landed, so
                // purge the LOCAL copy too — alarm, schedule store,
                // history and tray. The delete-failure path queued
                // this replay without removing anything locally, and
                // the replay used to only drop the queue entry: the
                // announcement stayed scheduled/shown on this phone
                // (and its alarm still fired) after its cloud doc was
                // deleted. A pending local edit that appeared during
                // the tombstone write is newer unsent intent — it is
                // preserved and judged by its own publish path (which
                // will meet the tombstone), never purged here.
                val copyAfterDelete = com.example.announcements.AnnouncementScheduleStore
                    .getAnnouncementById(appContext, deleteId)
                if (copyAfterDelete == null ||
                    (copyAfterDelete.cloudPublished && !copyAfterDelete.needsRepush)
                ) {
                    com.example.announcements.AnnouncementScheduledDispatcher
                        .purgeDeletedAnnouncementLocally(
                            appContext,
                            // Round 9 Area C (P2-4): the queue
                            // owner's history, not whoever is
                            // signed in after a mid-flight switch.
                            retryUid,
                            deleteId
                        )
                }
                Log.i(ANNOUNCEMENT_LOG_TAG, "pending announcement delete replayed on retry: $deleteId")
            }
        }
    }

    // Round 1 P2-4: how many announcements are saved on this phone but not
    // yet published to the cloud. Drives the persistent pending indicator
    // in Settings; 0 when nothing is waiting.
    suspend fun countPendingAnnouncementCloudWrites(
        context: Context,
        nowMillis: Long = System.currentTimeMillis()
    ): Int {
        val all = com.example.announcements.AnnouncementScheduleStore
            .getAllAnnouncements(context.applicationContext)
        // Fix R5-A-P3-3 (Round 5): an edit awaiting its re-push
        // (needsRepush) is pending work too — counting only !cloudPublished
        // hid it from the Settings indicator.
        // Fix 166 (Round 10 L4-P2-2): a window-passed item is still
        // pending work — it still has to publish late to the cloud — so
        // the old "not expired" filter no longer applies.
        // Round 5 Area C (P1): a queued pending DELETE is pending
        // work too — it was counted nowhere, so Settings showed 0
        // while a failed delete sat in the queue (and, before the
        // replay moved ahead of the early return, never replayed).
        // Round 8 Area C (P2): count only the signed-in account's
        // pending work — another account's preserved queue is not
        // this user's Settings indicator.
        val appContext = context.applicationContext
        // Round 9 Area C (P3-7): signed out (uid null) counts
        // NOTHING — the old code counted every account's
        // preserved pending work in the Settings indicator.
        val uid = currentAuthUid() ?: return 0
        val legacyPendingOwner = com.example.announcements.AnnouncementScheduleStore
            .pendingOwnerUserId(appContext)
        val ownItems = all.filter { item ->
            !item.isPendingWork ||
                com.example.announcements.AnnouncementScheduleStore
                    .pendingOwnerOf(item, legacyPendingOwner)
                    .let { it == null || it == uid }
        }
        val deleteOwners = com.example.announcements.AnnouncementScheduleStore
            .getPendingDeleteOwners(appContext)
        val ownDeletes = com.example.announcements.AnnouncementScheduleStore
            .getPendingDeletes(appContext)
            .filter { id ->
                (deleteOwners[id] ?: legacyPendingOwner)
                    .let { it == null || it == uid }
            }.toSet()
        return com.example.announcements.AnnouncementScheduleStore.pendingWorkCount(
            ownItems,
            ownDeletes
        )
    }

    suspend fun deleteAnnouncement(
        announcementId: String
    ): Result<Unit> = announcementWriteMutex.withLock {
        val cleanId = announcementId.trim()
        if (cleanId.isEmpty() || MilestoneAnnouncementManager.isMilestoneAnnouncementId(cleanId)) {
            return@withLock Result.failure(IllegalArgumentException("Invalid announcement id for cloud delete"))
        }
        // Round 9 Area C (P2-4): capture + re-check the uid
        // around the tombstone write. Signed out, no write is
        // attempted (the caller queues the pending delete
        // stamped with its owner); a mid-flight switch reports
        // failure so the caller queues the idempotent replay
        // instead of purging local state under the new account.
        val startUid = currentAuthUid()
            ?: return@withLock Result.failure(
                IllegalStateException("Not signed in")
            )
        // Fix 71: do NOT hard-delete the doc. Write a tombstone in the same
        // doc instead — other devices need the explicit "deleted" marker to
        // purge their local copies (a missing doc is indistinguishable from
        // a failed fetch while offline). Owner update is allowed by the
        // deployed rules (no field restriction on announcements create/update).
        val result = writeAnnouncementTombstone(cleanId)
        if (result.isSuccess && !authStillCurrent(startUid)) {
            return@withLock Result.failure(
                IllegalStateException("Account changed during announcement delete")
            )
        }
        result
    }

    // Fix R5-A-P3-2 (Round 5): the single tombstone write, shared by the
    // delete path and the retry loop's pending-delete replay.
    // Internal (not private) as a test seam for the timeout budget.
    internal suspend fun writeAnnouncementTombstone(announcementId: String, timeoutMs: Long = 4_000L): Result<Unit> {
        // Round 8 Area A P2 (tombstone timeout param): the
        // caller's remaining delete budget was accepted and
        // then ignored — the body hardcoded 4s, so a tombstone
        // near the deadline ran past it (and past the guard
        // expiry the budget protects). Honour the param; a
        // non-positive budget fails at once without writing.
        if (timeoutMs <= 0L) {
            return Result.failure(TimeoutException("Announcement cloud delete timed out"))
        }
        val cloudTombstone = runCatchingCancellable {
            withTimeoutOrNull(timeoutMs) {
                firestore.collection("announcements")
                    .document(announcementId)
                    .set(
                        mapOf(
                            "id" to announcementId,
                            "deleted" to true,
                            "deletedAtMillis" to System.currentTimeMillis()
                        ),
                        SetOptions.merge()
                    )
                    .await()
                Unit
            }
        }.onFailure { err ->
            // Cancellation is not a tombstone failure.
            if (err is CancellationException) throw err
            Log.i(
                ANNOUNCEMENT_LOG_TAG,
                "cloud tombstone failed: ${err.message}"
            )
        }
        val tombstoneError = cloudTombstone.exceptionOrNull()
        if (tombstoneError != null) return Result.failure(tombstoneError)
        if (cloudTombstone.getOrNull() == null) {
            return Result.failure(TimeoutException("Announcement cloud delete timed out"))
        }
        return Result.success(Unit)
    }

    /**
     * A-P3-2: fetchAnnouncementById returns null for three different reasons
     * — server-confirmed missing (deleted), unparseable doc, and transient
     * failure (offline/timeout) — and callers could not tell them apart, so
     * a deleted announcement kept showing from its local copy. This variant
     * keeps the distinction: only a server read that actually succeeded and
     * found no document is Missing.
     */
    sealed interface AnnouncementByIdResult {
        data class Found(val item: AnnouncementItem) : AnnouncementByIdResult
        object Missing : AnnouncementByIdResult
        // Fix 317 (code 137): a doc that exists but is tombstoned (owner
        // deleted) is neither Found (it parses to nothing) nor Missing
        // (it exists on the server) — the old code returned Unavailable
        // for it, which forced the notification-tap path to re-read the
        // whole collection just to learn the doc was deleted.
        object Tombstoned : AnnouncementByIdResult
        object Unavailable : AnnouncementByIdResult
    }

    suspend fun fetchAnnouncementByIdDetailed(announcementId: String): AnnouncementByIdResult {
        val cleanId = announcementId.trim()
        // Round 38 Area C (NEW-2): a definitively-invalid
        // id (mega / slash / "." / ".." / reserved) names
        // no doc that can exist — Missing, never
        // Unavailable: document(cleanId) threw on it and
        // the tap path answered Unavailable with a billed
        // full-collection fetch per spoofed tap. The id
        // itself is never logged (length only).
        if (!OrderedIdListStore.isValidAnnouncementId(cleanId)) {
            Log.w(
                ANNOUNCEMENT_LOG_TAG,
                "direct-detailed refused invalid id (length=${cleanId.length})"
            )
            return AnnouncementByIdResult.Missing
        }
        if (auth.currentUser == null) {
            Log.w(ANNOUNCEMENT_LOG_TAG, "direct-detailed(id=$cleanId) skipped: auth.currentUser is null")
            return AnnouncementByIdResult.Unavailable
        }
        runCatchingCancellable {
            withTimeoutOrNull(1_500L) {
                auth.currentUser?.getIdToken(false)?.await()
            }
        }
        // Query ONLY the configured named database (R.string.firestore_database_id); never hit non-existent (default) DB.
        return try {
            val snap = withTimeoutOrNull(ANNOUNCEMENT_FETCH_TIMEOUT_MS) {
                firestore.collection("announcements").document(cleanId).get(Source.SERVER).await()
            } ?: return AnnouncementByIdResult.Unavailable
            if (snap.metadata.isFromCache) return AnnouncementByIdResult.Unavailable
            if (!snap.exists()) {
                Log.w(ANNOUNCEMENT_LOG_TAG, "direct-detailed(id=$cleanId) Missing on server")
                return AnnouncementByIdResult.Missing
            }
            // Fix 317 (code 137): a tombstoned doc parses to nothing, so
            // without this check it fell through to Unavailable below and
            // the caller re-read the whole collection to find the
            // tombstone. Name it directly — the server read already
            // succeeded, so the caller can purge on this alone.
            if (AnnouncementParser.isDeletedDocument(snap.data)) {
                Log.w(ANNOUNCEMENT_LOG_TAG, "direct-detailed(id=$cleanId) Tombstoned on server")
                return AnnouncementByIdResult.Tombstoned
            }
            val parsed = AnnouncementParser.parseAnnouncementDocument(
                id = snap.id,
                data = snap.data,
                allowInactiveOrExpired = true
            )
            if (parsed != null) AnnouncementByIdResult.Found(parsed) else AnnouncementByIdResult.Unavailable
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(
                ANNOUNCEMENT_LOG_TAG,
                "direct-detailed(id=$cleanId) Failed: ${e::class.java.simpleName}: ${e.message}"
            )
            AnnouncementByIdResult.Unavailable
        }
    }

    suspend fun fetchAnnouncementById(announcementId: String): AnnouncementItem? {
        val cleanId = announcementId.trim()
        // Round 38 Area C (NEW-2): same invalid-id
        // refusal as the detailed fetch — the retry
        // path must not throw inside document() or
        // log a mega id either.
        if (!OrderedIdListStore.isValidAnnouncementId(cleanId)) {
            Log.w(
                ANNOUNCEMENT_LOG_TAG,
                "direct skipped: invalid announcementId (length=${cleanId.length})"
            )
            return null
        }
        val currentUser = auth.currentUser
        if (currentUser == null) {
            Log.w(ANNOUNCEMENT_LOG_TAG, "direct(id=$cleanId) skipped: auth.currentUser is null")
            return null
        }

        runCatchingCancellable {
            withTimeoutOrNull(1_500L) {
                currentUser.getIdToken(false).await()
            }
        }

        // Query ONLY the configured named database (R.string.firestore_database_id); never hit non-existent (default) DB.
        return fetchSingleAnnouncementFromDb(firestore, "primary", cleanId)
    }

    private suspend fun fetchSingleAnnouncementFromDb(
        db: FirebaseFirestore,
        dbLabel: String,
        announcementId: String
    ): AnnouncementItem? {
        val docRef = db.collection("announcements").document(announcementId)
        return fetchAnnouncementByIdWithTimeoutRetry(
            dbLabel = dbLabel,
            announcementId = announcementId,
            fetchServer = {
                val snap = docRef.get(Source.SERVER).await()
                AnnouncementSingleSnapshot(
                    exists = snap.exists(),
                    isFromCache = snap.metadata.isFromCache,
                    id = snap.id,
                    data = snap.data
                )
            },
            fetchDefault = {
                val snap = docRef.get().await()
                AnnouncementSingleSnapshot(
                    exists = snap.exists(),
                    isFromCache = snap.metadata.isFromCache,
                    id = snap.id,
                    data = snap.data
                )
            },
            onFinalFailure = { err ->
                handleFirestoreError(err, OperationType.GET, docRef.path, auth)
            }
        )
    }

    internal suspend fun fetchAnnouncementByIdWithTimeoutRetry(
        dbLabel: String = "primary",
        announcementId: String,
        timeoutMs: Long = ANNOUNCEMENT_FETCH_TIMEOUT_MS,
        backoffDelays: LongArray = longArrayOf(300L, 750L),
        refreshAuthToken: suspend () -> Unit = {
            runCatchingCancellable {
                withTimeoutOrNull(1_000L) {
                    auth.currentUser?.getIdToken(false)?.await()
                }
            }
        },
        fetchServer: suspend () -> AnnouncementSingleSnapshot,
        fetchDefault: suspend () -> AnnouncementSingleSnapshot,
        onFinalFailure: (Exception) -> Unit = {}
    ): AnnouncementItem? {
        var lastServerError: Exception? = null
        for (attempt in 0..backoffDelays.size) {
            try {
                val snap = withTimeoutOrNull(timeoutMs) {
                    fetchServer()
                }
                if (snap == null) {
                    lastServerError = TimeoutException(
                        "Timed out reading announcements/$announcementId ($dbLabel) after ${timeoutMs}ms (attempt ${attempt + 1})"
                    )
                    Log.w(
                        ANNOUNCEMENT_LOG_TAG,
                        "direct($dbLabel, id=$announcementId) Timeout after ${timeoutMs}ms (attempt ${attempt + 1})"
                    )
                } else if (snap.isFromCache) {
                    lastServerError = IllegalStateException(
                        "Server read returned cached snapshot for announcements/$announcementId ($dbLabel)"
                    )
                    Log.w(
                        ANNOUNCEMENT_LOG_TAG,
                        "direct($dbLabel, id=$announcementId) Rejected cached snapshot on server attempt ${attempt + 1}"
                    )
                } else if (snap.exists) {
                    val parsed = AnnouncementParser.parseAnnouncementDocument(
                        id = snap.id,
                        data = snap.data,
                        allowInactiveOrExpired = true
                    )
                    if (parsed != null) {
                        Log.i(
                            ANNOUNCEMENT_LOG_TAG,
                            "direct($dbLabel, id=$announcementId) Loaded(hasButton=${parsed.hasActionButton})"
                        )
                        return parsed
                    }
                    Log.w(
                        ANNOUNCEMENT_LOG_TAG,
                        "direct($dbLabel, id=$announcementId) Failed: live document unparseable"
                    )
                    return null
                } else {
                    Log.w(
                        ANNOUNCEMENT_LOG_TAG,
                        "direct($dbLabel, id=$announcementId) Missing on server"
                    )
                    return null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastServerError = e
                Log.w(
                    ANNOUNCEMENT_LOG_TAG,
                    "direct($dbLabel, id=$announcementId) Failed attempt ${attempt + 1}: ${e::class.java.simpleName}: ${e.message}"
                )
            }
            if (attempt < backoffDelays.size) {
                delay(backoffDelays[attempt])
                refreshAuthToken()
            }
        }

        return try {
            val fallbackSnap = withTimeoutOrNull(timeoutMs) {
                fetchDefault()
            }
            when {
                fallbackSnap == null -> {
                    val timeoutErr = TimeoutException(
                        "Timed out default read for announcements/$announcementId ($dbLabel) after ${timeoutMs}ms"
                    )
                    Log.w(
                        ANNOUNCEMENT_LOG_TAG,
                        "direct($dbLabel, id=$announcementId) Failed fallback: Timeout after ${timeoutMs}ms"
                    )
                    onFinalFailure(lastServerError ?: timeoutErr)
                    null
                }
                fallbackSnap.isFromCache -> {
                    Log.w(
                        ANNOUNCEMENT_LOG_TAG,
                        "direct($dbLabel, id=$announcementId) Failed: rejected stale cache fallback"
                    )
                    onFinalFailure(
                        lastServerError ?: IllegalStateException("Direct announcement live read failed; cache suppressed")
                    )
                    null
                }
                fallbackSnap.exists -> {
                    val parsed = AnnouncementParser.parseAnnouncementDocument(
                        id = fallbackSnap.id,
                        data = fallbackSnap.data,
                        allowInactiveOrExpired = true
                    )
                    if (parsed != null) {
                        Log.i(
                            ANNOUNCEMENT_LOG_TAG,
                            "direct($dbLabel, id=$announcementId) Loaded via default server source(hasButton=${parsed.hasActionButton})"
                        )
                    } else {
                        Log.w(
                            ANNOUNCEMENT_LOG_TAG,
                            "direct($dbLabel, id=$announcementId) Failed: default server doc unparseable"
                        )
                    }
                    parsed
                }
                else -> {
                    Log.w(
                        ANNOUNCEMENT_LOG_TAG,
                        "direct($dbLabel, id=$announcementId) Missing on default server source"
                    )
                    null
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(
                ANNOUNCEMENT_LOG_TAG,
                "direct($dbLabel, id=$announcementId) Failed: ${e::class.java.simpleName}: ${e.message}"
            )
            onFinalFailure(lastServerError ?: e)
            null
        }
    }

    companion object {
        private val syncMutex = Mutex()
        private val globalStatsMutex = Mutex()
        // Round 9 Area C (P2-4): announcement publish / retry /
        // delete serialize on ONE mutex. Repository instances
        // are created per call site (VM, OneCroreApp, workers),
        // so the mutex lives in the companion — an instance
        // mutex serialized nothing. Without it a retry replay
        // could tombstone an announcement a concurrent publish
        // had just landed (or publish over a concurrent
        // delete), each acting on the other's stale snapshot.
        private val announcementWriteMutex = Mutex()

        // Round 21 Area A P2-1: pending-clear retries +
        // device-key minting are process-wide (see
        // retryPendingClears) — repository instances are
        // created per call site.
        private val pendingClearLock = Any()
        private val pendingClearRetries =
            mutableMapOf<String, Map<String, String?>>()
        // Round 19 Area A P3-5: minting is serialized so
        // two concurrent pushes cannot mint rival keys
        // and overwrite each other's stamp identity.
        private val deltaDeviceKeyLock = Any()

        /** Round 21 Area A P3-1: keys a pending-clear
         *  retry may remove — only those still holding
         *  the exact value the failed clear captured,
         *  or already absent (the stamped commit then
         *  flushes the on-disk copy). A key holding a
         *  newer claimed value, and any key the sweep
         *  never captured, stands. */
        internal fun pendingClearRetryRemovals(
            retries: Map<String, Map<String, String?>>,
            current: Map<String, *>
        ): Set<String> {
            val removals = mutableSetOf<String>()
            for (expected in retries.values) {
                for ((key, value) in expected) {
                    if (!current.containsKey(key) ||
                        current[key] == value
                    ) {
                        removals.add(key)
                    }
                }
            }
            return removals
        }

        /** Test seam: seed a failed-clear retry entry
         *  exactly as notePendingClearRetry records it. */
        internal fun notePendingClearRetryForTest(
            entry: String,
            expected: Map<String, String?>
        ) {
            synchronized(pendingClearLock) {
                pendingClearRetries[entry] =
                    (pendingClearRetries[entry]
                        ?: emptyMap()) + expected
            }
        }

        internal fun clearPendingClearRetriesForTest() {
            synchronized(pendingClearLock) {
                pendingClearRetries.clear()
            }
        }

        // Round 16 Area A P1-2: per-op Firestore bounds
        // inside the detached sync + bounded syncMutex
        // waits for delete/export/restore.
        const val SYNC_FIRESTORE_READ_TIMEOUT_MS = 10_000L
        const val SYNC_FIRESTORE_WRITE_TIMEOUT_MS = 15_000L
        const val SYNC_MUTEX_WAIT_MS = 30_000L
        const val DELETE_SYNC_MUTEX_WAIT_MS = 30_000L

        /** A sync write timed out and may still land. */
        class SyncLandingUnknownException(
            message: String
        ) : TimeoutException(message)

        // Landing barrier: the latest timed-out sync
        // write Task, chained. syncMutex is released
        // only after it settles, so delete/restore/export
        // can never race the late write; their bounded
        // wait fails landing-unknown meanwhile.
        private val syncLandingBarrierLock = Any()
        private var syncLandingBarrier: Job? = null

        internal fun registerSyncLandingBarrier(
            task: com.google.android.gms.tasks.Task<*>
        ) {
            synchronized(syncLandingBarrierLock) {
                val previous = syncLandingBarrier
                syncLandingBarrier = CoroutineScope(
                    SupervisorJob() + Dispatchers.IO
                ).launch {
                    previous?.join()
                    runCatching { task.await() }
                }
            }
        }

        internal fun currentSyncLandingBarrier(): Job? =
            synchronized(syncLandingBarrierLock) {
                syncLandingBarrier
            }

        /**
         * Round 16 Area A P1-2: bounded mutex acquisition.
         * False = not acquired within [waitMs] (caller
         * fails landing-unknown / retry, never hangs).
         * Cancellation of the wait itself propagates.
         */
        internal suspend fun tryAcquireMutexBounded(
            mutex: Mutex,
            waitMs: Long
        ): Boolean {
            if (waitMs <= 0L) return mutex.tryLock()
            return withTimeoutOrNull(waitMs) {
                mutex.lock()
                true
            } ?: false
        }

        // Round 16 Area A P3-2: global-stats server
        // outcomes serialize monotonically by FETCH START
        // sequence. A slow fetch that started before a
        // newer load/listener outcome applied is stale:
        // its ConfirmedMissing must not clear the newer
        // cache (and its Loaded must not overwrite it).
        private val globalStatsSeqLock = Any()
        private var globalStatsNextSeq = 0L
        private var globalStatsAppliedServerSeq = 0L

        internal fun claimGlobalStatsFetchSeq(): Long =
            synchronized(globalStatsSeqLock) {
                ++globalStatsNextSeq
            }

        /** True + records [seq] when it is not stale. */
        internal fun tryApplyGlobalStatsServerSeq(
            seq: Long
        ): Boolean = synchronized(globalStatsSeqLock) {
            if (seq < globalStatsAppliedServerSeq) {
                false
            } else {
                globalStatsAppliedServerSeq = seq
                true
            }
        }

        /** Listener server event: freshest by definition;
         *  every fetch started before it becomes stale. */
        internal fun claimFreshGlobalStatsServerSeq(): Long =
            synchronized(globalStatsSeqLock) {
                val seq = ++globalStatsNextSeq
                globalStatsAppliedServerSeq = seq
                seq
            }

        internal fun withGlobalStatsSeqLock(
            block: () -> Unit
        ) {
            synchronized(globalStatsSeqLock, block)
        }

        internal fun resetGlobalStatsSeqForTest() {
            synchronized(globalStatsSeqLock) {
                globalStatsNextSeq = 0L
                globalStatsAppliedServerSeq = 0L
            }
        }
    
        const val ONE_CRORE = 10_000_000L
        // Round 2 Area A P3-9: hard cap for any single day/counter
        // count, local or cloud (mirrors the DAO/backup caps). A
        // poisoned cloud value above it must not enter Room.
        const val MAX_COUNT = 100_000_000L
        // Round 10 Area A P3-5: one cap for creation and backup.
        const val MAX_CUSTOM_COUNTERS = BackupCodec.MAX_BACKUP_COUNTERS
        const val DEFAULT_DAILY_TARGET = 2600
        private const val RECREATED_COUNTER_PREFS_NAME =
            "one_crore_recreated_counters"
        private const val SYNC_WARNING_PREFS_NAME =
            "one_crore_sync_warnings"
        // Round 17 Area A P1: pending delta-push records +
        // this device's stamp key (see PendingDeltaPush).
        private const val PENDING_DELTA_PREFS_NAME =
            "one_crore_pending_delta_pushes"
        // Quota fix (owner order 28 Dec 2026): stamps for
        // the windowed history sync + announcement sweep
        // below. Values are millis only, never counts.
        private const val QUOTA_SYNC_PREFS_NAME =
            "one_crore_quota_sync_stamps"
        // A normal sync reads only the last 8 days of
        // daily_counts (today - 7 .. today, future-dated
        // docs included). The whole history is read at
        // most once per FULL_HISTORY_RECONCILE_INTERVAL_MS,
        // on a phone with no local days (restore), or on a
        // manual Sync Now. Before this, EVERY sync read
        // EVERY day doc: a 30-day user paid ~33 reads per
        // sync, ~15 syncs/day, and the 50k/day free quota
        // broke at ~75-80 active users.
        internal const val HISTORY_SYNC_WINDOW_DAYS = 7L
        internal const val FULL_HISTORY_RECONCILE_INTERVAL_MS =
            7L * 24L * 60L * 60L * 1000L
        // Announcements: a normal poll runs only the two
        // app-written scopes (endAtMillis >= now and
        // deleted == true); the full 13-scope sweep that
        // also catches console/malformed doc shapes runs
        // at most once per this interval. Every query
        // bills a minimum of one read even when empty, so
        // 13 scopes cost >=13 reads per poll.
        internal const val ANNOUNCEMENT_FULL_SWEEP_INTERVAL_MS =
            24L * 60L * 60L * 1000L

        internal fun historyFetchCutoffKey(today: LocalDate): String =
            today.minusDays(HISTORY_SYNC_WINDOW_DAYS).toString()

        internal fun shouldFetchFullHistory(
            hasLocalDays: Boolean,
            lastFullFetchMillis: Long,
            nowMillis: Long,
            forceFull: Boolean
        ): Boolean =
            forceFull ||
                !hasLocalDays ||
                lastFullFetchMillis <= 0L ||
                nowMillis - lastFullFetchMillis >=
                FULL_HISTORY_RECONCILE_INTERVAL_MS

        internal fun shouldRunAnnouncementFullSweep(
            lastFullSweepMillis: Long,
            nowMillis: Long
        ): Boolean =
            lastFullSweepMillis <= 0L ||
                nowMillis - lastFullSweepMillis >=
                ANNOUNCEMENT_FULL_SWEEP_INTERVAL_MS
        private const val KEY_DELTA_DEVICE = "_device"
        // P3-2: attempt stamp forcing real writes on
        // pending-clear retries (see pendingClearRetries).
        private const val KEY_PENDING_CLEAR_ATTEMPT =
            "_clear_attempt"
        internal const val DELTA_KIND_DAY = "day"
        internal const val DELTA_KIND_COUNTER = "counter"
        /** deltaPushIds map cap (rules enforce the same). */
        internal const val MAX_DELTA_STAMPS = 16

        internal fun encodePendingDeltaPush(
            push: PendingDeltaPush
        ): String = listOf(
            push.pushId,
            push.snapshotCount.toString(),
            push.snapshotUpdatedAtMillis.toString(),
            push.baseline.toString()
        ).joinToString("|")

        /**
         * Round 40 Area A F1: the only device-key shape
         * this app has ever minted (Round 17):
         * UUID hex, dashes stripped, first 16 chars —
         * 16 lowercase hex. Anything else in prefs is
         * corrupt and must not be trusted as the
         * deltaPushIds map key. Pure for tests.
         */
        internal fun validDeltaDeviceKey(
            raw: String?
        ): String? = raw?.takeIf { key ->
            key.length == 16 && key.all {
                it in '0'..'9' || it in 'a'..'f'
            }
        }

        // Round 40 Area A F4: raw-length judge BEFORE
        // split/parse. A real record is ~61 chars
        // (pushId + 3 bounded numbers); a corrupt mega
        // value was split whole and its mega-digit
        // fields parsed on every claim. Over-cap reads
        // as no record (a fresh claim overwrites it).
        internal const val MAX_PENDING_DELTA_RAW_CHARS = 128

        internal fun decodePendingDeltaPush(
            raw: String?
        ): PendingDeltaPush? {
            if (raw == null ||
                raw.length > MAX_PENDING_DELTA_RAW_CHARS
            ) {
                return null
            }
            val parts = raw.split("|")
            if (parts.size != 4) return null
            val pushId = parts[0].takeIf {
                it.isNotBlank() && it.length <= 64
            } ?: return null
            val snapshotCount = parts[1].toLongOrNull()
                ?.takeIf { it in 0L..MAX_COUNT } ?: return null
            val updatedAt = parts[2].toLongOrNull()
                ?.takeIf { it >= 0L } ?: return null
            val baseline = parts[3].toLongOrNull()
                ?.takeIf { it == -1L || it in 0L..MAX_COUNT }
                ?: return null
            return PendingDeltaPush(
                pushId, snapshotCount, updatedAt, baseline
            )
        }

        // Round 18 Area A P3-5: raw stamp-map iteration
        // cap. Rules cap the stored map at MAX_DELTA_STAMPS,
        // but a crafted/admin-written doc must not make
        // the phone walk an unbounded map on every push.
        internal const val MAX_RAW_DELTA_STAMP_ENTRIES = 64

        /**
         * A fresh pushId carrying its claim time:
         * "t<base36 millis>-<random hex>". The stamp map
         * stores only device -> pushId, so the claim time
         * rides in the id itself — eviction can then drop
         * the OLDEST stamp first instead of an arbitrary
         * (alphabetical) one. Legacy ids (plain hex, no
         * prefix) parse as claimed-at 0 = oldest.
         */
        internal fun newDeltaPushId(
            nowMillis: Long = System.currentTimeMillis()
        ): String {
            val random = UUID.randomUUID().toString()
                .replace("-", "").take(16)
            return "t" + nowMillis.coerceAtLeast(0L)
                .toString(36) + "-" + random
        }

        /** Claim time embedded in a pushId; 0 = legacy /
         *  unparseable (treated as oldest for eviction). */
        internal fun deltaPushIdClaimedAtMillis(
            pushId: String
        ): Long {
            if (!pushId.startsWith("t")) return 0L
            val stamp = pushId.substring(1)
                .substringBefore('-', "")
            if (stamp.isEmpty() || stamp.length > 12) return 0L
            val millis = stamp.toLongOrNull(36) ?: return 0L
            // Plausible claim window (2000..2100); anything
            // else is crafted and must not win eviction
            // forever by claiming the far future.
            return millis.takeIf {
                it in 946_684_800_000L..4_102_444_800_000L
            } ?: 0L
        }

        /**
         * Bounded parse of a cloud doc's deltaPushIds.
         * Iteration is capped; [ownDeviceKey] is ALSO
         * looked up directly, so this device's stamp is
         * found even in an oversized crafted map where
         * the bounded walk never reaches it. The result
         * is capped at [MAX_DELTA_STAMPS] (own entry plus
         * the newest others), so a heal rewrite of a
         * crafted oversized map stays inside the rules.
         */
        internal fun parseDeltaStamps(
            raw: Any?,
            ownDeviceKey: String? = null
        ): Map<String, String> {
            val map = raw as? Map<*, *> ?: return emptyMap()
            fun validPair(k: Any?, v: Any?): Pair<String, String>? {
                // Round 41 Area A F1: length judged
                // BEFORE isNotBlank — a mega key/value
                // was whitespace-scanned whole on
                // every sync before the cap rejected it.
                val key = (k as? String)?.takeIf {
                    it.length <= 64 && it.isNotBlank()
                } ?: return null
                val value = (v as? String)?.takeIf {
                    it.length <= 64 && it.isNotBlank()
                } ?: return null
                return key to value
            }
            val parsed = LinkedHashMap<String, String>()
            for ((k, v) in map.entries
                .take(MAX_RAW_DELTA_STAMP_ENTRIES)) {
                validPair(k, v)?.let { (key, value) ->
                    parsed[key] = value
                }
            }
            if (!ownDeviceKey.isNullOrBlank() &&
                ownDeviceKey !in parsed
            ) {
                validPair(ownDeviceKey, map[ownDeviceKey])
                    ?.let { (key, value) -> parsed[key] = value }
            }
            if (parsed.size <= MAX_DELTA_STAMPS) return parsed
            val own = ownDeviceKey?.let { key ->
                parsed[key]?.let { key to it }
            }
            val newestOthers = parsed.entries
                .filter { it.key != ownDeviceKey }
                .sortedWith(
                    compareByDescending<Map.Entry<String, String>> {
                        deltaPushIdClaimedAtMillis(it.value)
                    }.thenBy { it.key }
                )
                .take(MAX_DELTA_STAMPS - if (own != null) 1 else 0)
                .associate { it.key to it.value }
            return if (own != null) {
                newestOthers + own
            } else {
                newestOthers
            }
        }

        /** Round 19 Area A P3-5: a freshly minted device
         *  key is usable only when its commit actually
         *  persisted — memory alone (which commit()
         *  updates even on disk failure) proves nothing. */
        internal fun deltaDeviceKeyCommitUsable(
            committed: Boolean
        ): Boolean = committed

        /** Round 20 Area A P2-1: a pending-delta claim is
         *  usable only when its commit actually persisted
         *  (see deltaDeviceKeyCommitUsable). On failure the
         *  record is dropped from memory so the retry
         *  re-claims and must re-commit before pushing. */
        internal fun pendingDeltaClaimCommitUsable(
            committed: Boolean
        ): Boolean = committed

        /** Round 20 Area A P3-1: post-push reconcile may
         *  clear the pending record only when the landed
         *  value was accounted — the rebase updated rows,
         *  or the baseline already holds the landed value.
         *  A 0-row rebase over a stale baseline (manual
         *  race) keeps the record unless the baseline is
         *  advanced by the manual branch. */
        internal fun reconcileAccountedAfterRebase(
            rebasedRows: Int,
            baselineAfter: Long,
            finalCount: Long
        ): Boolean = rebasedRows > 0 ||
            baselineAfter == finalCount

        /**
         * Round 19 Area A P3-6: is a standing pending-delta
         * record still the live claim for the delta now
         * being pushed, or is it spent?
         *
         * Legit retry (landing unknown, reconcile never
         * ran): baseline and count are exactly where the
         * claim left them — baseline unchanged, count at
         * or above the snapshot (taps since only grow it).
         * Reuse, so the stamp check can recognise the
         * landed delta.
         *
         * Spent: the delta was already accounted but the
         * clear failed / was lost to process death.
         *  - baseline reached the snapshot (classic), or
         *  - baseline MOVED from the claim's baseline at
         *    all: a rebase/adopt/manual landing accounted
         *    the delta and moved it. The clear-failure
         *    case the old check missed: baseline 100,
         *    snapshot 110, another phone lowered the
         *    cloud to 50, the push landed 60 and rebased
         *    baseline+count to 60, the clear was lost,
         *    taps reached 65 — baseline (60) was still
         *    below the snapshot (110), so the record was
         *    reused, the stamp matched, and reconcile
         *    rebased 65 back to 60. Taps eaten.
         *  - count fell below the snapshot with the
         *    baseline unmoved: something rebased the
         *    count without the baseline; the snapshot no
         *    longer describes this row.
         * A fresh claim in every spent case is safe: if
         * the old delta never landed, the fresh delta is
         * computed from the current count/baseline; if it
         * did land, that landing is already inside the
         * current baseline/count relationship.
         */
        internal fun pendingDeltaRecordReusable(
            existing: PendingDeltaPush,
            baseline: Long,
            currentCount: Long
        ): Boolean =
            baseline == existing.baseline &&
                baseline < existing.snapshotCount &&
                currentCount >= existing.snapshotCount

        /**
         * Round 19 Area A P3-3: post-push reconcile found
         * the row manual-edited mid-push, so the compare-
         * and-clear no-ops. The pending record may be
         * cleared only if the landed cloud value is first
         * accounted as the row's baseline (manual count /
         * pending / flag preserved) — and only when that
         * value is one WE wrote: a claimed delta that
         * landed, or the snapshot's own manual absolute
         * set. A metadata-only push wrote no count, so
         * advancing the baseline to the cloud value would
         * hide a genuine other-phone move from the manual
         * conflict check; that row keeps its stale
         * baseline (and its record) and conflicts honestly.
         */
        internal fun manualEditReconcileAdvancesBaseline(
            claimedDelta: Boolean,
            snapshotWasManual: Boolean,
            localIsManual: Boolean,
            rowChangedSinceSnapshot: Boolean
        ): Boolean = localIsManual &&
            rowChangedSinceSnapshot &&
            (claimedDelta || snapshotWasManual)

        /** True when this device's stamp already landed. */
        internal fun deltaStampAlreadyLanded(
            stamps: Map<String, String>,
            deviceKey: String,
            pushId: String
        ): Boolean = stamps[deviceKey] == pushId

        /**
         * Stamps with this device's pushId recorded, capped
         * at [MAX_DELTA_STAMPS] entries (ours always kept;
         * other devices' stamps survive a normal
         * multi-phone account, so their retries stay
         * idempotent too).
         *
         * Round 18 Area A P3-5 bound, honestly: the rules
         * cap the map at 16 devices. With more than 16
         * devices pushing the same doc, the OLDEST stamp
         * (by embedded claim time; legacy ids oldest) is
         * evicted — if that device then retries a
         * landing-unknown delta after eviction, its stamp
         * is absent and the delta can double-count. That
         * needs >16 devices on one account AND a retry
         * delayed past 16 other devices' pushes of the
         * same day/counter; least-recent-first eviction
         * makes the evicted retry the least likely one.
         * Raising the cap needs a rules change + deploy.
         */
        internal fun mergedDeltaStamps(
            stamps: Map<String, String>,
            deviceKey: String,
            pushId: String
        ): Map<String, String> {
            val others = stamps.filterKeys { it != deviceKey }
                .entries
                .sortedWith(
                    compareByDescending<Map.Entry<String, String>> {
                        deltaPushIdClaimedAtMillis(it.value)
                    }.thenBy { it.key }
                )
                .take(MAX_DELTA_STAMPS - 1)
                .associate { it.key to it.value }
            return others + (deviceKey to pushId)
        }
        const val CLOUD_SYNC_TIMEOUT_MS = 10_000L
        // Round 6 Area A P2: per-phase delete bounds.
        const val DELETE_PHASE_TIMEOUT_MS = 20_000L
        const val DELETE_AUTH_TIMEOUT_MS = 30_000L
        // Round 13 Area A P3-12: delete-wipe page size (one
        // Firestore batch per page; batch cap is 500).
        const val DELETE_WIPE_PAGE_SIZE = 500L

        /**
         * Round 7 Area A P1 (delete timeout landing semantics):
         * a timeout awaiting a Firestore/Auth Task does NOT
         * cancel the underlying write — it may still land.
         * Treating it as a plain failure released the guard,
         * restored the pill/groups and rolled the tombstone
         * back while the tombstone/Auth delete landed behind
         * the user's back. This failure means "may have
         * landed": no rollback, no restore; retry delete to
         * finish (idempotent) instead.
         */
        class DeleteLandingUnknownException(
            message: String,
            cause: Throwable? = null
        ) : TimeoutException(message) {
            init { if (cause != null) initCause(cause) }
        }

        /** Remaining slice of the total delete budget for one
         *  phase: never more than the phase cap, never past
         *  the deadline (guard expiry bound). */
        internal fun deletePhaseBudgetMillis(
            deadlineMillis: Long,
            phaseCapMillis: Long,
            nowMillis: Long = System.currentTimeMillis()
        ): Long = minOf(phaseCapMillis, deadlineMillis - nowMillis)
            .coerceAtLeast(0L)

        // Fix 112 (Round 6 S6-P1-1): surfaced when a sync finds the cloud
        // profile missing for an account that has synced before — the
        // account was deleted on another device. Kept under 80 chars so
        // MainViewModel.mapSyncErrorMessage shows it whole.
        const val ACCOUNT_DELETED_ON_ANOTHER_DEVICE_MESSAGE =
            "Account deleted on another device. Please sign out and sign in again."
        // Round 17 Area A P3-1: uid-bound sync account switch.
        const val SYNC_ACCOUNT_CHANGED_MESSAGE =
            "Sync account changed — will retry for the current account."
        const val GLOBAL_STATS_FETCH_TIMEOUT_MS = 9_000L
        const val ANNOUNCEMENT_FETCH_TIMEOUT_MS = GLOBAL_STATS_FETCH_TIMEOUT_MS
        const val GLOBAL_STATS_LOG_TAG = "GlobalStats"
        const val ANNOUNCEMENT_LOG_TAG = "Announcements"

        // Fix 166 (Round 10 L4-P2-2): ids of announcements whose scheduled
        // window passed while this phone was offline and which therefore
        // published late (no push went out). Settings reads this set to
        // show the "scheduled time passed while offline" notice; the
        // owner dismisses it. Kept forever until dismissed — a late
        // publish is a fact about that announcement, and re-showing it
        // after a restart is correct until the owner has seen it.
        const val MISSED_WINDOW_ANNOUNCEMENT_PREFS_NAME = "one_crore_announcement_retry_prefs"
        const val MISSED_WINDOW_ANNOUNCEMENT_IDS_KEY = "missed_window_announcement_ids"

        fun getMissedWindowAnnouncementIds(context: Context): Set<String> {
            val prefs = context.applicationContext
                .getSharedPreferences(MISSED_WINDOW_ANNOUNCEMENT_PREFS_NAME, Context.MODE_PRIVATE)
            return prefs.safeGetStringSet(MISSED_WINDOW_ANNOUNCEMENT_IDS_KEY)
        }

        fun clearMissedWindowAnnouncements(context: Context) {
            context.applicationContext
                .getSharedPreferences(MISSED_WINDOW_ANNOUNCEMENT_PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(MISSED_WINDOW_ANNOUNCEMENT_IDS_KEY)
                .apply()
        }

        internal fun recordMissedWindowAnnouncement(context: Context, announcementId: String) {
            if (announcementId.isBlank()) return
            val prefs = context.applicationContext
                .getSharedPreferences(MISSED_WINDOW_ANNOUNCEMENT_PREFS_NAME, Context.MODE_PRIVATE)
            val updated = getMissedWindowAnnouncementIds(context) + announcementId
            prefs.edit().putStringSet(MISSED_WINDOW_ANNOUNCEMENT_IDS_KEY, updated).apply()
        }

        /**
         * Round 10 Area A P3-7: parse one cloud document, or
         * return null (logged) when it is malformed. A bare
         * toObject throw used to fail the whole sync, and the
         * same doc poisoned every later sync identically.
         * Cancellation still propagates.
         */
        internal fun <T> parseCloudDocOrNull(
            docId: String,
            parse: () -> T?
        ): T? = try {
            parse()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(
                "DuroodRepository",
                "skipping malformed cloud doc $docId: " +
                    "${e::class.java.simpleName}: ${e.message}"
            )
            null
        }

        /**
         * Round 11 Area A P3-3: salvage a numeric field from a
         * malformed cloud doc's raw map. Integral numbers and
         * numeric strings are exact; fractional / non-numeric /
         * missing values are NOT guessed (null), so a doc whose
         * count cannot be read exactly is never overwritten.
         */
        internal fun salvageCloudLong(raw: Any?): Long? = when (raw) {
            is Long -> raw
            is Int -> raw.toLong()
            is Short -> raw.toLong()
            is Byte -> raw.toLong()
            is Double -> raw.takeIf {
                it.isFinite() && it == Math.floor(it) &&
                    it >= Long.MIN_VALUE.toDouble() &&
                    it <= Long.MAX_VALUE.toDouble()
            }?.toLong()
            is Float -> salvageCloudLong(raw.toDouble())
            // Round 41 Area A F1: span-judge before
            // parse (BackupCodec pattern) — a mega
            // digit/padding string was trim-copied and
            // parsed whole on every sync. Padded-valid
            // values (span <= 32) still salvage.
            // Round 59 Area A F2: Nd digits /
            // thousands separators salvage like
            // the other numeric judges (shared
            // normalise); fractional and No
            // superscripts still reject.
            is String -> BackupCodec.boundedTrimmedSpan(raw, 32)
                ?.let {
                    // Round 60 Area A F5: grouped
                    // judge — malformed grouping
                    // rejects instead of inventing
                    // a salvaged count; legit
                    // separators read like 1,000.
                    BackupCodec.parseGroupedLongOrNull(
                        BackupCodec.normalizeNdDigits(it)
                    )
                }
            else -> null
        }

        /** Salvaged day model, or null when the count itself
         *  cannot be read exactly (unsafe to heal/overwrite). */
        internal fun salvageCloudDay(
            docId: String,
            data: Map<String, Any?>?
        ): FirestoreDailyCount? {
            if (data == null) return null
            val count = salvageCloudLong(data["count"]) ?: return null
            return FirestoreDailyCount(
                id = docId,
                userId = data["userId"] as? String ?: "",
                dateKey = docId,
                count = count,
                clientUpdatedAt = salvageCloudLong(data["clientUpdatedAt"]) ?: 0L,
                manualEditAtMillis =
                    salvageCloudLong(data["manualEditAtMillis"]) ?: 0L,
                dailyTarget = (salvageCloudLong(data["dailyTarget"]) ?: 0L)
                    .coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
            )
        }

        /** Salvaged counter model, or null when the count
         *  cannot be read exactly. */
        internal fun salvageCloudCounter(
            docId: String,
            data: Map<String, Any?>?
        ): FirestoreCustomCounter? {
            if (data == null) return null
            val count = salvageCloudLong(data["currentCount"]) ?: return null
            return FirestoreCustomCounter(
                id = docId,
                userId = data["userId"] as? String ?: "",
                name = data["name"] as? String ?: "Counter",
                targetCount = salvageCloudLong(data["targetCount"]) ?: 1L,
                currentCount = count,
                clientUpdatedAt = salvageCloudLong(data["clientUpdatedAt"]) ?: 0L,
                manualEditAtMillis =
                    salvageCloudLong(data["manualEditAtMillis"]) ?: 0L
            )
        }

        /**
         * Round 14 Area A P2-1: per-field salvage of a
         * malformed / no-setup cloud profile. Null = the
         * field cannot be read exactly (wrong type,
         * fractional, blank) and the heal must take it from
         * the local row instead of guessing. Numeric
         * strings salvage exactly (salvageCloudLong);
         * target / reminder values are coerced into the
         * ranges the app itself enforces, so a healed doc
         * never carries an out-of-range plan or time.
         */
        data class SalvagedCloudProfile(
            val displayName: String? = null,
            val dailyTarget: Int? = null,
            val reminder1Hour: Int? = null,
            val reminder1Minute: Int? = null,
            val reminder2Hour: Int? = null,
            val reminder2Minute: Int? = null,
            val remindersEnabled: Boolean? = null,
            val themeMode: String? = null,
            val startedAtMillis: Long = 0L,
            val displayNameStamp: Long? = null,
            val dailyTargetStamp: Long? = null,
            val remindersStamp: Long? = null,
            val themeStamp: Long? = null,
            val updatedAtMillis: Long = 0L
        )

        internal fun salvageCloudProfile(
            data: Map<String, Any?>?
        ): SalvagedCloudProfile {
            if (data == null) return SalvagedCloudProfile()
            fun stamp(key: String): Long? = boundedCloudMillis(
                salvageCloudLong(data[key]) ?: 0L
            ).takeIf { it > 0L }
            fun millis(raw: Any?): Long = boundedCloudMillis(
                when (raw) {
                    is com.google.firebase.Timestamp ->
                        raw.toDate().time
                    else -> salvageCloudLong(raw) ?: 0L
                }
            )
            val started = listOf(
                millis(data["startedAtMillis"]),
                millis(data["startDate"]),
                millis(data["createdAt"])
            ).filter { it > 0L }.minOrNull() ?: 0L
            return SalvagedCloudProfile(
                // Round 41 Area A F1: bounded name
                // extraction, no isNotBlank scan /
                // trim copy of a mega cloud name;
                // blank still reads as absent (null),
                // never as the "Friend" fallback.
                displayName = (data["displayName"] as? String)
                    ?.let { boundedCleanNameOrNull(it) },
                dailyTarget = salvageCloudLong(data["dailyTarget"])
                    ?.coerceIn(1L, ONE_CRORE)?.toInt(),
                reminder1Hour = salvageCloudLong(data["reminder1Hour"])
                    ?.coerceIn(0L, 23L)?.toInt(),
                reminder1Minute =
                    salvageCloudLong(data["reminder1Minute"])
                        ?.coerceIn(0L, 59L)?.toInt(),
                reminder2Hour = salvageCloudLong(data["reminder2Hour"])
                    ?.coerceIn(0L, 23L)?.toInt(),
                reminder2Minute =
                    salvageCloudLong(data["reminder2Minute"])
                        ?.coerceIn(0L, 59L)?.toInt(),
                remindersEnabled = when (val raw =
                    data["remindersEnabled"]) {
                    is Boolean -> raw
                    // Round 41 Area A F1: span <= 8
                    // judged before trim/lowercase —
                    // mega padding around "true" still
                    // salvages, mega content drops.
                    is String -> when (
                        BackupCodec.boundedTrimmedSpan(raw, 8)
                            ?.lowercase()
                    ) {
                        "true" -> true
                        "false" -> false
                        else -> null
                    }
                    else -> null
                },
                themeMode = (data["themeMode"] as? String)
                    ?.takeIf {
                        it.length <= 64 && it.isNotBlank()
                    }
                    ?.let {
                        com.example.ui.theme.AppThemeMode
                            .fromStorageKey(it).storageKey
                    },
                startedAtMillis = started,
                displayNameStamp = stamp("displayNameUpdatedAtMillis"),
                dailyTargetStamp = stamp("dailyTargetUpdatedAtMillis"),
                remindersStamp = stamp("remindersUpdatedAtMillis"),
                themeStamp = stamp("themeUpdatedAtMillis"),
                updatedAtMillis = millis(data["updatedAt"])
            )
        }

        /**
         * Round 14 Area A P2-1: heal merge for a malformed
         * cloud profile. The old heal pushed the local row
         * WHOLE, reverting every newer field another phone
         * had written into the damaged doc (only one field
         * needed the wrong type for the whole doc to parse
         * as malformed). Now each field group resolves by
         * its stamp: a salvageable cloud field carrying a
         * stamp NEWER than the local field's stamp wins;
         * anything unstamped, older, or unreadable heals
         * from the local row (an unstamped cloud stub with
         * defaults must never revert a setup-complete
         * local profile). Local target / reminder values
         * are coerced too — the heal payload used to push
         * them raw. Started keeps the earliest evidence.
         */
        internal fun mergeMalformedProfileHeal(
            rawLocal: UserProfileEntity,
            cloud: SalvagedCloudProfile
        ): UserProfileEntity {
            // Round 15 Area A P3-1: bounded local side,
            // same as the normal merge.
            val local = sanitizedLocalProfileForMerge(rawLocal)
            fun cloudWins(
                cloudStamp: Long?,
                localStamp: Long
            ): Boolean = cloudStamp != null &&
                cloudStamp > localStamp
            val nameFromCloud = cloud.displayName != null &&
                cloudWins(
                    cloud.displayNameStamp,
                    local.displayNameUpdatedAtMillis
                )
            val targetFromCloud = cloud.dailyTarget != null &&
                cloudWins(
                    cloud.dailyTargetStamp,
                    local.dailyTargetUpdatedAtMillis
                )
            val remindersFromCloud = cloudWins(
                cloud.remindersStamp,
                local.remindersUpdatedAtMillis
            )
            val themeFromCloud = cloud.themeMode != null &&
                cloudWins(
                    cloud.themeStamp,
                    local.themeUpdatedAtMillis
                )
            val localName = cleanProfileName(local.displayName)
            val localTarget =
                local.dailyTarget.coerceIn(1, ONE_CRORE.toInt())
            val localTheme = com.example.ui.theme.AppThemeMode
                .fromStorageKey(local.themeMode).storageKey
            return local.copy(
                displayName = if (nameFromCloud) {
                    cloud.displayName!!
                } else {
                    localName
                },
                dailyTarget = if (targetFromCloud) {
                    cloud.dailyTarget!!
                } else {
                    localTarget
                },
                setupCompleted = true,
                reminder1Hour = if (remindersFromCloud) {
                    cloud.reminder1Hour
                        ?: local.reminder1Hour.coerceIn(0, 23)
                } else {
                    local.reminder1Hour.coerceIn(0, 23)
                },
                reminder1Minute = if (remindersFromCloud) {
                    cloud.reminder1Minute
                        ?: local.reminder1Minute.coerceIn(0, 59)
                } else {
                    local.reminder1Minute.coerceIn(0, 59)
                },
                reminder2Hour = if (remindersFromCloud) {
                    cloud.reminder2Hour
                        ?: local.reminder2Hour.coerceIn(0, 23)
                } else {
                    local.reminder2Hour.coerceIn(0, 23)
                },
                reminder2Minute = if (remindersFromCloud) {
                    cloud.reminder2Minute
                        ?: local.reminder2Minute.coerceIn(0, 59)
                } else {
                    local.reminder2Minute.coerceIn(0, 59)
                },
                remindersEnabled = if (remindersFromCloud) {
                    cloud.remindersEnabled ?: local.remindersEnabled
                } else {
                    local.remindersEnabled
                },
                startedAtMillis = listOf(
                    local.startedAtMillis, cloud.startedAtMillis
                ).filter { it > 0L }.minOrNull() ?: 0L,
                updatedAtMillis = maxOf(
                    local.updatedAtMillis, cloud.updatedAtMillis
                ),
                themeMode = if (themeFromCloud) {
                    cloud.themeMode!!
                } else {
                    localTheme
                },
                displayNameUpdatedAtMillis = mergedProfileStamp(
                    localWins = !nameFromCloud,
                    valuesEqual = cloud.displayName == localName,
                    localStamp = local.displayNameUpdatedAtMillis,
                    cloudStamp = cloud.displayNameStamp
                ),
                dailyTargetUpdatedAtMillis = mergedProfileStamp(
                    localWins = !targetFromCloud,
                    valuesEqual = cloud.dailyTarget == localTarget,
                    localStamp = local.dailyTargetUpdatedAtMillis,
                    cloudStamp = cloud.dailyTargetStamp
                ),
                remindersUpdatedAtMillis = mergedProfileStamp(
                    localWins = !remindersFromCloud,
                    valuesEqual =
                        cloud.reminder1Hour ==
                            local.reminder1Hour.coerceIn(0, 23) &&
                            cloud.reminder1Minute ==
                                local.reminder1Minute.coerceIn(0, 59) &&
                            cloud.reminder2Hour ==
                                local.reminder2Hour.coerceIn(0, 23) &&
                            cloud.reminder2Minute ==
                                local.reminder2Minute.coerceIn(0, 59) &&
                            cloud.remindersEnabled ==
                                local.remindersEnabled,
                    localStamp = local.remindersUpdatedAtMillis,
                    cloudStamp = cloud.remindersStamp
                ),
                themeUpdatedAtMillis = mergedProfileStamp(
                    localWins = !themeFromCloud,
                    valuesEqual = cloud.themeMode == localTheme,
                    localStamp = local.themeUpdatedAtMillis,
                    cloudStamp = cloud.themeStamp
                )
            )
        }

        /**
         * Round 12 Area A P2-2: canonical heal payload for a
         * day doc, built ONLY from the fresh in-transaction
         * salvage. Count capped, stamps bounded (a far-future
         * manualEditAtMillis must not win every merge
         * forever), dailyTarget sanitized.
         */
        internal fun healedDayFields(
            uid: String,
            fresh: FirestoreDailyCount,
            nowMillis: Long = System.currentTimeMillis()
        ): Map<String, Any> {
            val fields = mutableMapOf<String, Any>(
                "userId" to uid,
                "dateKey" to fresh.dateKey,
                "count" to fresh.count.coerceIn(0L, MAX_COUNT),
                "clientUpdatedAt" to
                    boundedCloudMillis(fresh.clientUpdatedAt, nowMillis),
                "manualEditAtMillis" to
                    boundedCloudMillis(fresh.manualEditAtMillis, nowMillis)
            )
            // Round 45 Area A F1: dailyTarget is
            // optional in the rules but 1..10M when
            // present — writing the sanitized 0
            // rejected the heal itself. Omit it.
            val healedTarget =
                sanitizeCloudDailyTarget(fresh.dailyTarget)
            if (healedTarget > 0) {
                fields["dailyTarget"] = healedTarget
            }
            return fields
        }

        /** Counter twin of [healedDayFields]. Cloud metadata
         *  wins when it salvaged cleanly; local fills only the
         *  defaults a malformed name/target fell back to. */
        internal fun healedCounterFields(
            uid: String,
            fresh: FirestoreCustomCounter,
            localName: String?,
            localTargetCount: Long?,
            nowMillis: Long = System.currentTimeMillis()
        ): Map<String, Any> = mapOf(
            "userId" to uid,
            "name" to sanitizeCloudName(
                fresh.name.takeIf { it != "Counter" }
                    ?: localName ?: fresh.name,
                "Counter"
            ),
            "targetCount" to sanitizeCloudTarget(
                fresh.targetCount.takeIf { it != 1L }
                    ?: localTargetCount
                    ?: fresh.targetCount
            ),
            "currentCount" to fresh.currentCount.coerceIn(0L, MAX_COUNT),
            "clientUpdatedAt" to
                boundedCloudMillis(fresh.clientUpdatedAt, nowMillis),
            "manualEditAtMillis" to
                boundedCloudMillis(fresh.manualEditAtMillis, nowMillis)
        )

        /**
         * Round 13 Area A P3-1: the healed day as the merge
         * snapshot must see it — the FRESH in-transaction
         * salvage, bounded exactly like [healedDayFields]
         * writes it. Returning this (instead of a Boolean)
         * keeps the merge from resolving against the stale
         * fetch-time salvage.
         */
        internal fun healedDayModel(
            uid: String,
            fresh: FirestoreDailyCount,
            nowMillis: Long = System.currentTimeMillis()
        ): FirestoreDailyCount = FirestoreDailyCount(
            id = fresh.dateKey,
            userId = uid,
            dateKey = fresh.dateKey,
            count = fresh.count.coerceIn(0L, MAX_COUNT),
            clientUpdatedAt =
                boundedCloudMillis(fresh.clientUpdatedAt, nowMillis),
            manualEditAtMillis =
                boundedCloudMillis(fresh.manualEditAtMillis, nowMillis),
            dailyTarget = sanitizeCloudDailyTarget(fresh.dailyTarget)
        )

        /** Counter twin of [healedDayModel]. */
        internal fun healedCounterModel(
            uid: String,
            fresh: FirestoreCustomCounter,
            localName: String?,
            localTargetCount: Long?,
            nowMillis: Long = System.currentTimeMillis()
        ): FirestoreCustomCounter = FirestoreCustomCounter(
            id = fresh.id,
            userId = uid,
            name = sanitizeCloudName(
                fresh.name.takeIf { it != "Counter" }
                    ?: localName ?: fresh.name,
                "Counter"
            ),
            targetCount = sanitizeCloudTarget(
                fresh.targetCount.takeIf { it != 1L }
                    ?: localTargetCount
                    ?: fresh.targetCount
            ),
            currentCount = fresh.currentCount.coerceIn(0L, MAX_COUNT),
            clientUpdatedAt =
                boundedCloudMillis(fresh.clientUpdatedAt, nowMillis),
            manualEditAtMillis =
                boundedCloudMillis(fresh.manualEditAtMillis, nowMillis)
        )

        /**
         * Round 46 Area A F1: TYPE-valid but RULES-invalid
         * cloud docs. A doc whose fields all parse
         * (manualEditAtMillis = -5, deltaPushIds with 17
         * entries or a non-map, userId/dateKey disagreeing
         * with the path, a future createdAt, a profile
         * deleted = "yes" / deletedAtMillis = -5) never
         * entered the malformed-heal path, and the push
         * branches that do not write the damaged field
         * (delta / metadata / landed-already) were denied
         * by the rules' WHOLE-DOC validity check on every
         * sync — the row stayed pending forever, isolated
         * but never repaired. The builders below judge the
         * whole doc from a raw snapshot map and return
         * ONLY the repair fields for the invalid entries;
         * a legit doc returns empty, so legit pushes stay
         * byte-identical. Repairs ride the push
         * transaction's own update (payload fields win —
         * see [withCloudRepair]), a repair-only update
         * lands when the branch otherwise writes nothing,
         * and the fetch phase routes a rules-invalid doc
         * into the malformed heal so even a non-pending
         * row's doc is repaired. Identity / createdAt
         * repairs need the matching rules heal arm
         * (firestore.rules: a pin may move only when the
         * stored value is itself rules-invalid and the
         * incoming value is the path identity / a
         * non-future timestamp) — no delete+recreate, so
         * no window where the cloud doc is missing and
         * no count can be lost between the two writes.
         * Until those rules deploy, such a repair is
         * denied and isolated exactly as the unrepaired
         * push was (pending kept, honest warning).
         */
        internal const val CLOUD_TIMESTAMP_FUTURE_ALLOWANCE_MILLIS =
            600_000L

        /** A createdAt/updatedAt the rules refuse:
         *  missing, not a timestamp, or future past the
         *  clock-skew allowance (a legit server stamp a
         *  little ahead of this phone's clock is kept). */
        internal fun cloudTimestampNeedsRepair(
            raw: Any?,
            nowMillis: Long = System.currentTimeMillis()
        ): Boolean {
            val millis = (raw as? Timestamp)
                ?.toDate()?.time ?: return true
            // Round 62 Area A F1: ancient floor —
            // a pre-2000 createdAt/updatedAt (epoch
            // 0 included) read as a real creation
            // stamp forever; every sibling judge
            // floors at 2000. It repairs to the
            // server stamp like a future one (the
            // rules heal arms carry the same floor
            // so the pin may move).
            // Round 61 Area A F1: cap the repair
            // bound at the 2100 ceiling like every
            // sibling judge — a wall near Long.MAX
            // saturated the bound to Long.MAX, so
            // a Long.MAX createdAt/updatedAt read
            // as needing no repair and the rules-
            // invalid doc stayed poisoned forever.
            return millis < 946_684_800_000L ||
                millis > minOf(
                saturatingAddLong(
                    nowMillis,
                    CLOUD_TIMESTAMP_FUTURE_ALLOWANCE_MILLIS
                ),
                BackupCodec.MAX_PLAUSIBLE_MILLIS
            )
        }

        /** Repair value for a millis stamp field, or
         *  null when the stored value already passes:
         *  a Long in 0..now+7d. Negative / non-Long /
         *  far-future (merge-poison) stamps heal to
         *  their bounded salvage, exactly as the merge
         *  already judged them. */
        internal fun cloudStampRepairValue(
            raw: Any?,
            nowMillis: Long = System.currentTimeMillis()
        ): Long? {
            val value = raw as? Long
                ?: return boundedCloudMillis(
                    salvageCloudLong(raw) ?: 0L, nowMillis
                )
            // Round 61 Area A F1: the shared
            // maxAllowedMillis bound (now+7d
            // capped at the 2100 ceiling) — a
            // Long.MAX stamp under a Long.MAX
            // wall passed as valid and never
            // repaired; it now heals to the
            // bounded ceiling value.
            // Round 62 Area A F1: ancient floor
            // twin — a stamp in 1..pre-2000 passed
            // as valid while boundedCloudMillis
            // read it unknown (0), so the stored
            // poison never healed. 0 itself stays
            // legit (absent/unrecorded, no repair)
            // and an absent key is never written
            // by the containsKey-guarded callers.
            return if (value < 0L ||
                value in 1L until 946_684_800_000L ||
                value > BackupCodec
                    .maxAllowedMillis(nowMillis)
            ) {
                boundedCloudMillis(value, nowMillis)
            } else {
                null
            }
        }

        /** True when a stored count is not a Long in
         *  0..MAX_COUNT — an increment on it would land
         *  on the raw corrupt value, not the clamped
         *  count every reader judged. */
        internal fun cloudCountNeedsRepair(
            raw: Any?
        ): Boolean =
            (raw as? Long)?.let { it !in 0L..MAX_COUNT }
                ?: true

        /** Repair map for deltaPushIds, or null when
         *  the stored map already passes (a map of at
         *  most 16 usable stamps). A non-map or an
         *  oversized/junk-entry map heals to the bounded
         *  parse — this device's stamp preserved — so a
         *  metadata-only update is no longer denied by
         *  a field it never writes. */
        internal fun cloudDeltaStampsRepairValue(
            raw: Any?,
            ownDeviceKey: String? = null
        ): Map<String, String>? {
            val parsed = parseDeltaStamps(raw, ownDeviceKey)
            val map = raw as? Map<*, *> ?: return parsed
            if (map.size > MAX_DELTA_STAMPS) return parsed
            return if (parsed == map) null else parsed
        }

        /** Whole-doc repair fields for a day doc. */
        internal fun cloudDayRepairFields(
            data: Map<String, Any?>?,
            uid: String,
            dateKey: String,
            ownDeviceKey: String? = null,
            nowMillis: Long = System.currentTimeMillis()
        ): Map<String, Any> {
            if (data == null) return emptyMap()
            val fields = mutableMapOf<String, Any>()
            if (data["userId"] != uid) {
                fields["userId"] = uid
            }
            if (data["dateKey"] != dateKey) {
                fields["dateKey"] = dateKey
            }
            if (cloudCountNeedsRepair(data["count"])) {
                fields["count"] =
                    (salvageCloudLong(data["count"]) ?: 0L)
                        .coerceIn(0L, MAX_COUNT)
            }
            cloudStampRepairValue(
                data["clientUpdatedAt"], nowMillis
            )?.let { fields["clientUpdatedAt"] = it }
            if (data.containsKey("dailyTarget")) {
                val target = data["dailyTarget"] as? Long
                if (target == null ||
                    target !in 1L..10_000_000L
                ) {
                    fields["dailyTarget"] =
                        FieldValue.delete()
                }
            }
            if (data.containsKey("manualEditAtMillis")) {
                cloudStampRepairValue(
                    data["manualEditAtMillis"], nowMillis
                )?.let { fields["manualEditAtMillis"] = it }
            }
            if (data.containsKey("deltaPushIds")) {
                cloudDeltaStampsRepairValue(
                    data["deltaPushIds"], ownDeviceKey
                )?.let { fields["deltaPushIds"] = it }
            }
            if (cloudTimestampNeedsRepair(
                    data["createdAt"], nowMillis
                )
            ) {
                fields["createdAt"] =
                    FieldValue.serverTimestamp()
            }
            if (cloudTimestampNeedsRepair(
                    data["updatedAt"], nowMillis
                )
            ) {
                fields["updatedAt"] =
                    FieldValue.serverTimestamp()
            }
            return fields
        }

        /** Counter twin of [cloudDayRepairFields]. */
        internal fun cloudCounterRepairFields(
            data: Map<String, Any?>?,
            uid: String,
            ownDeviceKey: String? = null,
            nowMillis: Long = System.currentTimeMillis()
        ): Map<String, Any> {
            if (data == null) return emptyMap()
            val fields = mutableMapOf<String, Any>()
            if (data["userId"] != uid) {
                fields["userId"] = uid
            }
            val name = data["name"] as? String
            if (name == null || nameNeedsHeal(name)) {
                fields["name"] = sanitizeCloudName(
                    name ?: "Counter", "Counter"
                )
            }
            val target = data["targetCount"] as? Long
            if (target == null || target !in 1L..MAX_COUNT) {
                fields["targetCount"] = sanitizeCloudTarget(
                    salvageCloudLong(data["targetCount"]) ?: 1L
                )
            }
            if (cloudCountNeedsRepair(data["currentCount"])) {
                fields["currentCount"] =
                    (salvageCloudLong(data["currentCount"])
                        ?: 0L).coerceIn(0L, MAX_COUNT)
            }
            cloudStampRepairValue(
                data["clientUpdatedAt"], nowMillis
            )?.let { fields["clientUpdatedAt"] = it }
            if (data.containsKey("manualEditAtMillis")) {
                cloudStampRepairValue(
                    data["manualEditAtMillis"], nowMillis
                )?.let { fields["manualEditAtMillis"] = it }
            }
            if (data.containsKey("deltaPushIds")) {
                cloudDeltaStampsRepairValue(
                    data["deltaPushIds"], ownDeviceKey
                )?.let { fields["deltaPushIds"] = it }
            }
            if (cloudTimestampNeedsRepair(
                    data["createdAt"], nowMillis
                )
            ) {
                fields["createdAt"] =
                    FieldValue.serverTimestamp()
            }
            if (cloudTimestampNeedsRepair(
                    data["updatedAt"], nowMillis
                )
            ) {
                fields["updatedAt"] =
                    FieldValue.serverTimestamp()
            }
            return fields
        }

        /** Whole-doc repair fields for the profile doc.
         *  Core-field repairs are the bounded salvage
         *  the merge already judged; every profile write
         *  payload carries those fields itself and wins
         *  over this map (see [withCloudRepair]) — the
         *  fields that actually ride are the ones no
         *  payload writes: a non-bool deleted / negative
         *  deletedAtMillis (deleted, never guessed into
         *  a tombstone), a mismatched userId, and a
         *  missing/non-timestamp/future createdAt. */
        internal fun cloudProfileRepairFields(
            data: Map<String, Any?>?,
            uid: String,
            nowMillis: Long = System.currentTimeMillis()
        ): Map<String, Any> {
            if (data == null) return emptyMap()
            val fields = mutableMapOf<String, Any>()
            if (data["userId"] != uid) {
                fields["userId"] = uid
            }
            val displayName = data["displayName"] as? String
            if (displayName == null ||
                nameNeedsHeal(displayName)
            ) {
                fields["displayName"] =
                    cleanProfileName(displayName ?: "")
            }
            val dailyTarget = data["dailyTarget"] as? Long
            if (dailyTarget == null ||
                dailyTarget !in 1L..10_000_000L
            ) {
                fields["dailyTarget"] =
                    (salvageCloudLong(data["dailyTarget"])
                        ?: DEFAULT_DAILY_TARGET.toLong())
                        .coerceIn(1L, 10_000_000L)
            }
            if (data["setupCompleted"] !is Boolean) {
                // Payload wins on every profile write;
                // this only judges the doc rules-invalid.
                fields["setupCompleted"] = true
            }
            fun reminderRepair(
                key: String,
                range: LongRange,
                fallback: Long
            ) {
                val value = data[key] as? Long
                if (value == null || value !in range) {
                    fields[key] =
                        (salvageCloudLong(data[key])
                            ?: fallback)
                            .coerceIn(range.first, range.last)
                }
            }
            reminderRepair("reminder1Hour", 0L..23L, 18L)
            reminderRepair("reminder1Minute", 0L..59L, 0L)
            reminderRepair("reminder2Hour", 0L..23L, 21L)
            reminderRepair("reminder2Minute", 0L..59L, 0L)
            if (data["remindersEnabled"] !is Boolean) {
                fields["remindersEnabled"] =
                    salvageCloudProfile(data)
                        .remindersEnabled ?: true
            }
            if (data.containsKey("themeMode")) {
                val theme = data["themeMode"] as? String
                if (theme != "bw" && theme != "red") {
                    fields["themeMode"] =
                        com.example.ui.theme.AppThemeMode
                            .fromStorageKey(
                                theme?.takeIf {
                                    it.length <= 64
                                } ?: ""
                            ).storageKey
                }
            }
            for (key in listOf(
                "startedAtMillis",
                "displayNameUpdatedAtMillis",
                "dailyTargetUpdatedAtMillis",
                "remindersUpdatedAtMillis",
                "themeUpdatedAtMillis"
            )) {
                if (data.containsKey(key)) {
                    cloudStampRepairValue(
                        data[key], nowMillis
                    )?.let { fields[key] = it }
                }
            }
            if (data.containsKey("deleted") &&
                data["deleted"] !is Boolean
            ) {
                // Not a tombstone the app can read
                // (getBoolean never returns true for it);
                // deleting the field keeps the account
                // alive instead of guessing a deletion.
                fields["deleted"] = FieldValue.delete()
            }
            if (data.containsKey("deletedAtMillis")) {
                val deletedAt =
                    data["deletedAtMillis"] as? Long
                // Round 63 Area A F2: an ancient
                // (1..pre-2000) or far-future
                // deletedAtMillis is millis poison
                // like every sibling stamp — it
                // passed the old null/negative
                // judge, the rules accepted it
                // (>= 0 only), and the tombstone
                // stamp stayed nonsense forever.
                // A real tombstone (deleted ==
                // true) heals to the bounded
                // salvage (ancient reads 0 =
                // unknown, future caps at now+7d)
                // so the deletion itself is never
                // guessed away; without a
                // tombstone the poison field
                // deletes, exactly as a negative
                // one did. 0 stays legit unknown.
                val poisoned = deletedAt == null ||
                    deletedAt < 0L ||
                    deletedAt in
                    1L until 946_684_800_000L ||
                    deletedAt > BackupCodec
                        .maxAllowedMillis(nowMillis)
                if (poisoned) {
                    fields["deletedAtMillis"] =
                        if (data["deleted"] == true &&
                            deletedAt != null &&
                            deletedAt > 0L
                        ) {
                            boundedCloudMillis(
                                deletedAt, nowMillis
                            )
                        } else {
                            FieldValue.delete()
                        }
                }
            }
            if (cloudTimestampNeedsRepair(
                    data["createdAt"], nowMillis
                )
            ) {
                fields["createdAt"] =
                    FieldValue.serverTimestamp()
            }
            if (cloudTimestampNeedsRepair(
                    data["updatedAt"], nowMillis
                )
            ) {
                fields["updatedAt"] =
                    FieldValue.serverTimestamp()
            }
            return fields
        }

        /** Repair fields under a push payload: the
         *  payload's own fields always win (a manual
         *  stamp, merged delta stamps, the merged
         *  profile), the repair fills exactly the
         *  damaged fields the branch does not write.
         *  An empty repair returns the payload itself,
         *  so a legit push is byte-identical. */
        internal fun withCloudRepair(
            payload: Map<String, Any>,
            repair: Map<String, Any>
        ): Map<String, Any> =
            if (repair.isEmpty()) payload
            else repair + payload

        /**
         * Round 13 Area A P2-1: a malformed cloud profile
         * (doc exists, parse failed) that this phone cannot
         * heal from a setup-complete local row must be
         * REPORTED — sync used to fall through every profile
         * branch when the local row was not pending and
         * report plain success, forever.
         */
        internal fun malformedCloudProfileWarning(
            cloudDocExists: Boolean,
            cloudProfileParsed: Boolean,
            localSetupCompleted: Boolean
        ): String? =
            if (cloudDocExists && !cloudProfileParsed &&
                !localSetupCompleted
            ) {
                "Your profile record in the cloud is damaged " +
                    "and could not be repaired from this phone — " +
                    "please contact support."
            } else {
                null
            }

        /**
         * Round 13 Area A P3-3: cloud counters skipped
         * because a local row with the same id belongs to
         * another account on this phone were silent — sync
         * reported plain success while those counters never
         * downloaded.
         */
        internal fun otherAccountCounterWarning(
            count: Int
        ): String? = if (count <= 0) {
            null
        } else {
            "$count counter(s) from the cloud were not " +
                "downloaded — a counter with the same id on " +
                "this phone belongs to another account. " +
                "Please contact support."
        }

        /**
         * Round 13 Area A P3-12: delete-wipe page progress —
         * a page that returns the same ids after a successful
         * batch delete means the deletes are not landing;
         * stop instead of paging forever.
         */
        internal fun wipePageMadeProgress(
            previousPageIds: Set<String>,
            currentPageIds: Set<String>
        ): Boolean =
            previousPageIds.isEmpty() ||
                currentPageIds != previousPageIds

        /**
         * Round 12 Area A P3-1: sync warning for cloud docs
         * whose id itself is invalid (not a date / not a
         * counter id). They were skipped silently — sync
         * reported plain success while a damaged record sat
         * in the cloud forever. The raw id is never echoed
         * (it is untrusted and unbounded).
         */
        internal fun invalidCloudDocWarning(
            kind: String,
            count: Int
        ): String? = if (count <= 0) {
            null
        } else {
            "$count $kind record(s) in the cloud have an " +
                "invalid id and were skipped — they cannot be " +
                "repaired safely. Please contact support."
        }

        /**
         * Round 46 Area A F2: a LOCAL row whose identity
         * (dateKey / counter id) the cloud rules and
         * backup encode refuse is quarantined in place:
         * push and export skip it, it stays on the
         * phone, and the user is told — never a silent
         * drop, never a doomed push pending forever
         * with only a generic refusal. A future-dated
         * day leaves quarantine by itself when its
         * date arrives. Pure for tests.
         */
        internal fun invalidIdentityWarning(
            kind: String,
            count: Int
        ): String? = if (count <= 0) {
            null
        } else {
            "$count $kind record(s) on this phone have a " +
                "damaged date or id and could not be " +
                "uploaded or included in a backup yet — " +
                "they stay on this phone. Please contact " +
                "support if this keeps happening."
        }

        /**
         * Round 47 Area A F2: exact invalid-identity
         * counts over the bounded DAO candidate
         * queries (pending or not). The SQL filter
         * is only a superset pre-filter; these
         * judges are the same ones push/export use,
         * so a candidate the SQL over-selected
         * never warns. Pure for tests.
         */
        internal fun countInvalidDayIdentities(
            candidateKeys: List<String>
        ): Int = candidateKeys.count {
            !BackupCodec.isValidDateKey(it)
        }

        internal fun countInvalidCounterIdentities(
            candidateIds: List<String>
        ): Int = candidateIds.count {
            !BackupCodec.isValidId(it)
        }

        /**
         * Round 12 Area A P3-2: a locally-deleted counter's
         * cloud doc is present when it is in the parsed map
         * OR in the malformed set — the tombstone hard-delete
         * used to drop the local row while the malformed doc
         * stayed, and a later successful heal resurrected
         * the deleted counter.
         */
        internal fun deletedCounterCloudDocPresent(
            inCloudMap: Boolean,
            inMalformedSet: Boolean
        ): Boolean = inCloudMap || inMalformedSet

        /**
         * Round 12 Area A P3-5: final cloud count for a delta
         * push, capped at MAX_COUNT. The increment used to
         * push the real doc past the cap (rules reject
         * > MAX_COUNT, so the whole batch transaction failed
         * and sync wedged). At/over the cap the caller writes
         * this absolute value instead of incrementing.
         */
        internal fun cappedDeltaFinalCount(
            cloudCount: Long,
            delta: Long
        ): Long = (cloudCount.coerceIn(0L, MAX_COUNT) +
            // Round 15 Area A P3-5: saturate the delta
            // before adding — a poisoned Long.MAX delta
            // overflowed the sum negative, and the
            // coerceAtMost then returned a negative final
            // count (and within-cap said true, so the
            // increment itself blew past the rules cap).
            delta.coerceIn(0L, MAX_COUNT)).coerceAtMost(MAX_COUNT)

        /** True when a delta push may use FieldValue.increment
         *  (final count stays within the cap). */
        internal fun deltaPushWithinCap(
            cloudCount: Long,
            delta: Long
        ): Boolean = cloudCount.coerceIn(0L, MAX_COUNT) +
            delta.coerceIn(0L, MAX_COUNT) <= MAX_COUNT

        /**
         * Round 15 Area A P3-5: count - baseline without
         * overflow. A poisoned count/baseline pair
         * (Long.MAX - Long.MIN) wrapped to a negative or
         * huge positive delta; saturate to the count cap
         * the push can actually carry.
         */
        internal fun saturatingDelta(
            count: Long,
            baseline: Long
        ): Long {
            val safeCount = count.coerceIn(0L, MAX_COUNT)
            val safeBaseline = baseline.coerceIn(0L, MAX_COUNT)
            return safeCount - safeBaseline
        }

        /**
         * Round 11 Area A P3-2: how many NEW cloud counters may
         * be inserted without passing the cap (never negative;
         * a legacy over-cap local set inserts none).
         */
        internal fun cloudCounterInsertAllowance(activeLocalCount: Int): Int =
            (MAX_CUSTOM_COUNTERS - activeLocalCount).coerceAtLeast(0)

        /**
         * Round 3 Area A P1-2: the delta-sync baseline for a restored
         * row. The merged count is max(local, backup).
         * - Local count wins: local taps beyond the backup are this
         *   device's unsynced delta — preserve the local baseline so
         *   exactly that delta (and only it) pushes.
         * - A pending manual edit wins absolutely on push, so its
         *   baseline is preserved untouched (no delta is ever sent).
         * - Backup wins/equal and the backup carries its export-time
         *   baseline: baseline = max(local baseline, backup baseline)
         *   capped at the merged count — the already-synced part is
         *   never re-pushed, the backup's own unsynced part still is.
         * - Backup wins/equal, old backup with no baseline but an
         *   export time at/after the row's edit time: the exported
         *   count is treated as already in the cloud (baseline =
         *   merged). If the cloud is actually behind, the delta-0
         *   reconcile re-baselines to the cloud count and the next
         *   sync uploads the difference — nothing is lost, and the
         *   common already-synced case never doubles.
         * - No export evidence at all: preserve the local baseline
         *   (Round 2 behaviour).
         */
        internal fun restoreBaseline(
            localCount: Long,
            localBaseline: Long,
            localIsManualEdit: Boolean,
            backupCount: Long,
            backupBaseline: Long,
            backupUpdatedAtMillis: Long,
            exportedAtMillis: Long
        ): Long {
            val merged = maxOf(localCount, backupCount)
            if (localIsManualEdit) return localBaseline
            if (backupCount < localCount) return localBaseline
            if (backupBaseline >= 0L) {
                return maxOf(localBaseline, minOf(merged, backupBaseline))
                    .coerceAtMost(merged)
            }
            if (exportedAtMillis > 0L && backupUpdatedAtMillis <= exportedAtMillis) {
                return merged
            }
            return localBaseline
        }

        // Round 3 Area A P2-5: cloud field bounds. Counts were capped
        // (MAX_COUNT) but name/target/dateKey/dailyTarget/timestamps
        // entered Room unbounded from a poisoned or crafted cloud doc:
        // a 1MB name, a target of Long.MAX, a dateKey that is not a
        // date (later used as a Firestore doc id + History key), a
        // dailyTarget that breaks streak maths, or a far-future
        // manualEditAtMillis that wins every merge forever.
        internal fun isValidCloudDateKey(
            dateKey: String,
            today: LocalDate = LocalDate.now()
        ): Boolean {
            if (!Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(dateKey)) return false
            return try {
                val parsed = LocalDate.parse(dateKey)
                // +2 days: another timezone's "today" can be ahead.
                !parsed.isBefore(LocalDate.of(2000, 1, 1)) &&
                    !parsed.isAfter(today.plusDays(2))
            } catch (_: Exception) {
                false
            }
        }

        /**
         * Round 45 Area A F1: a push failure that
         * isolates to ONE row. A rules denial
         * (PERMISSION_DENIED) or an invalid-argument
         * rejection (corrupt doc id / field shape)
         * will fail identically on every retry, so
         * the row stays pending with an honest
         * warning and the rest of the chunk /
         * counters proceed. Transient failures
         * (unavailable, deadline, aborted) still
         * abort the sync so its retry semantics
         * stand. Pure for tests.
         */
        internal fun isolatablePushFailure(
            codeName: String?
        ): Boolean = codeName == "PERMISSION_DENIED" ||
            codeName == "INVALID_ARGUMENT"

        internal fun isIsolatablePushFailure(
            error: Throwable
        ): Boolean {
            var current: Throwable? = error
            while (current != null) {
                val code = (current as?
                    com.google.firebase.firestore
                        .FirebaseFirestoreException)?.code?.name
                if (code != null) {
                    return isolatablePushFailure(code)
                }
                current = current.cause
            }
            return false
        }

        /** Client stamp for a push payload: a legit
         *  stamp passes byte-identically (0 =
         *  unrecorded included); a corrupt stamp
         *  (negative / ancient / far-future) heals
         *  to the push time instead of rejecting
         *  the whole transaction or winning every
         *  later merge. Pure for tests. */
        internal fun pushClientStamp(
            stamp: Long,
            nowMillis: Long = System.currentTimeMillis()
        ): Long = if (stampNeedsHeal(stamp, nowMillis)) {
            healedWriteStamp(nowMillis)
        } else {
            stamp
        }

        internal fun boundedCloudMillis(
            millis: Long,
            nowMillis: Long = System.currentTimeMillis()
        ): Long {
            // 0 = absent. Anything before 2000 or more than 7 days in
            // the future (clock skew allowance) is poison, not a time.
            if (millis <= 0L) return 0L
            if (millis < 946_684_800_000L) return 0L
            // Round 57 Area A F7: saturating
            // bound (now near Long.MAX wrapped).
            // Round 58 Area A F6: low end too —
            // now=0 capped at 604800000 (pre-2000)
            // and now=Long.MIN capped negative,
            // both handed back as a "time". A
            // bound below the plausible floor
            // reads unknown (0), like the stamp
            // itself would.
            // Round 59 Area A F6: plausible
            // ceiling 2100-01-01 — a wall clock
            // at Long.MAX made the cap Long.MAX
            // and poison stamps passed whole.
            val capMillis = minOf(
                saturatingAddLong(
                    nowMillis,
                    7L * 24L * 60L * 60L * 1000L
                ),
                4_102_444_800_000L
            )
            if (capMillis < 946_684_800_000L) {
                return 0L
            }
            return minOf(millis, capMillis)
        }

        /**
         * Round 15 Area A P3-1: the LOCAL row entering a
         * profile merge, bounded like the cloud side. The
         * normal merge coerced cloud reminders/stamps but
         * took local reminder times, startedAt and field
         * stamps raw — a poisoned local row (crafted
         * restore, corrupt write) carried hour=99 into
         * Room/cloud and a far-future stamp won every
         * field merge forever. Merge decisions and the
         * merged row use this copy; the raw row stays the
         * compare-and-upsert expectation.
         */
        internal fun sanitizedLocalProfileForMerge(
            local: UserProfileEntity,
            nowMillis: Long = System.currentTimeMillis()
        ): UserProfileEntity = local.copy(
            dailyTarget = local.dailyTarget
                .coerceIn(1, ONE_CRORE.toInt()),
            reminder1Hour = local.reminder1Hour.coerceIn(0, 23),
            reminder1Minute = local.reminder1Minute.coerceIn(0, 59),
            reminder2Hour = local.reminder2Hour.coerceIn(0, 23),
            reminder2Minute = local.reminder2Minute.coerceIn(0, 59),
            startedAtMillis = boundedCloudMillis(
                local.startedAtMillis, nowMillis
            ),
            lastSyncedAtMillis = boundedCloudMillis(
                local.lastSyncedAtMillis, nowMillis
            ),
            updatedAtMillis = boundedCloudMillis(
                local.updatedAtMillis, nowMillis
            ),
            displayNameUpdatedAtMillis = boundedCloudMillis(
                local.displayNameUpdatedAtMillis, nowMillis
            ),
            dailyTargetUpdatedAtMillis = boundedCloudMillis(
                local.dailyTargetUpdatedAtMillis, nowMillis
            ),
            remindersUpdatedAtMillis = boundedCloudMillis(
                local.remindersUpdatedAtMillis, nowMillis
            ),
            themeUpdatedAtMillis = boundedCloudMillis(
                local.themeUpdatedAtMillis, nowMillis
            )
        )

        /**
         * Round 14 Area A P3-8: profile-name cleaning in one
         * place — trim, surrogate-safe 80-char cap (a plain
         * take(80) split an emoji pair at the boundary and
         * stored a lone high surrogate), trim again (the cut
         * can expose trailing spaces), never blank.
         */
        internal fun cleanProfileName(
            raw: String,
            fallback: String = "Friend"
        ): String = boundedCleanNameOrNull(raw)
            ?: boundedCleanNameOrNull(fallback)
            ?: "Friend"

        /**
         * Round 41 Area A F1: bounded name cleaning.
         * The old trim() copied a corrupt mega cloud /
         * counter name whole (every sync, at the
         * sanitizeCloudName choke) before the 80-char
         * cap cut it. Here only the first 80 chars
         * past the leading whitespace are ever copied
         * — exactly what trim-then-truncate kept —
         * so padded-valid and over-cap names clean
         * identically, and an all-whitespace name
         * reads as absent (null) with no copy at all.
         * Pure for tests.
         */
        internal fun boundedCleanNameOrNull(
            raw: String
        ): String? {
            // Round 55 Area A F2 + Round 56 F4: ONE
            // strip-then-cap judge — leading padding /
            // invisibles skipped inside the bounded
            // larger window, embedded invisibles strip
            // BEFORE the 80 cap (they no longer eat an
            // 80-char window and truncate the real
            // name), invisible-only reads absent,
            // internal Urdu ZWNJ/ZWJ stay.
            return boundedCleanedNameOrNull(raw)
        }

        /**
         * Round 41 Area A F1: earliest-day dateKey is
         * judged by length (exactly 10, yyyy-MM-dd)
         * before LocalDate.parse — a corrupt mega
         * dateKey was handed to the parser whole on
         * every profile heal. Pure for tests.
         */
        internal fun parseEarliestDateKeyMillis(
            key: String?,
            zoneId: java.time.ZoneId =
                java.time.ZoneId.systemDefault(),
            today: LocalDate = LocalDate.now(zoneId)
        ): Long? {
            if (key == null || key.length != 10) return null
            // Round 55 Area A F1 + Round 56 F5: the ONE
            // valid range (BackupCodec.isValidDateKey
            // against the same today the DAO bound
            // used) — an ancient/far-future key that
            // parses is still not a real earliest day.
            if (!BackupCodec.isValidDateKey(key, today)) {
                return null
            }
            return try {
                // Timezone-safe floor: 2000-01-01 east
                // of UTC starts before MIN_MILLIS, and
                // that startedAt then failed backup
                // encode's isAllowedMillis. Clamping to
                // MIN_MILLIS still lands on 2000-01-01
                // local in every eastern zone, and
                // western zones start after it already.
                maxOf(
                    LocalDate.parse(key)
                        .atStartOfDay(zoneId)
                        .toInstant()
                        .toEpochMilli(),
                    BackupCodec.MIN_MILLIS
                )
            } catch (_: Exception) {
                null
            }
        }

        internal fun sanitizeCloudName(name: String, fallback: String): String =
            cleanProfileName(name, fallback)

        internal fun sanitizeCloudTarget(target: Long): Long =
            target.coerceIn(1L, MAX_COUNT)

        internal fun sanitizeCloudDailyTarget(target: Int): Int =
            if (target in 1..10_000_000) target else 0

        internal fun isValidCloudCounterId(id: String): Boolean =
            id.length in 1..128 && Regex("^[a-zA-Z0-9_\\-]+$").matches(id)

        /**
         * Round 5 Area A P2: counter metadata merge rule. Pending
         * local metadata (rename/target not yet uploaded) always
         * wins and uploads; cloud metadata wins only over a
         * non-pending row when it changed since the last sync.
         */
        internal fun preferCloudCounterMetadata(
            localMetadataPending: Boolean,
            cloudUpdatedMillis: Long,
            lastSyncedAtMillis: Long
        ): Boolean = !localMetadataPending && cloudUpdatedMillis > lastSyncedAtMillis

        /**
         * Round 7 Area A P2 (profile stamp fabrication): does a
         * pending local profile field win over the cloud field?
         * Round 6 let any pending row win a field whose cloud
         * stamp was absent (legacy doc) or older than the local
         * stamp — but setup/restore stamped fields the user
         * never edited, so a fabricated stamp beat a genuine
         * newer edit from a legacy client. Now: a stamped cloud
         * field is beaten only by a newer local stamp; an
         * unstamped (legacy) cloud field is beaten only by a
         * local stamp newer than the cloud doc's own updatedAt;
         * no local stamp never wins on its own (the legacy
         * whole-row case is handled by the caller).
         */
        internal fun profileFieldLocalWins(
            localPending: Boolean,
            localStamp: Long,
            cloudStamp: Long?,
            cloudUpdatedMillis: Long
        ): Boolean {
            if (!localPending) return false
            if (cloudStamp != null) return localStamp > cloudStamp
            return localStamp > 0L && localStamp > cloudUpdatedMillis
        }

        /**
         * The stamp the merged field carries: the winning
         * side's stamp, never max(both) — max attached the
         * losing side's edit time to the winner's value, and
         * that fabricated stamp then beat genuine edits in
         * later merges. Equal values keep the later evidence.
         */
        internal fun mergedProfileStamp(
            localWins: Boolean,
            valuesEqual: Boolean,
            localStamp: Long,
            cloudStamp: Long?
        ): Long = when {
            valuesEqual -> maxOf(localStamp, cloudStamp ?: 0L)
            localWins -> localStamp
            else -> cloudStamp ?: 0L
        }

        /**
         * Pure conflict resolution rule for daily counts:
         * - If no local record exists (`local == null`), pull the cloud count (`pendingSync = false`).
         * - A MANUAL correction on another phone wins over this phone's OLDER
         *   count, even when smaller: when `cloudManualEditAtMillis` (the
         *   correction's client time) is newer than this row's last change
         *   and this row is not itself a newer manual edit, the cloud count
         *   is adopted as-is. (Fix 120, Round 7 S-P2-1 — the old code did
         *   maxOf unconditionally, so the other phone re-pushed the higher
         *   count and the reduction ping-ponged and died. The old KDoc
         *   claimed "the device count wins" for today; the code never did
         *   that — maxOf was the rule, and it still is for normal counting.)
         * - Otherwise (normal counting): the larger count (`maxOf(local.count, cloudCount)`) wins;
         *   cloud NEVER overwrites local with a smaller number.
         */
        fun resolveDailyCountConflict(
            uid: String,
            dateKey: String,
            todayDateKey: String,
            local: DailyCountEntity?,
            cloudCount: Long,
            cloudUpdatedAtMillis: Long,
            cloudDailyTarget: Int = 0,
            cloudManualEditAtMillis: Long = 0L
        ): DailyCountEntity {
            val safeCloudCount = cloudCount.coerceIn(0L, MAX_COUNT)
            val safeCloudTarget = sanitizeCloudDailyTarget(cloudDailyTarget)
            val safeCloudUpdatedAt = boundedCloudMillis(cloudUpdatedAtMillis)
            if (local == null) {
                return DailyCountEntity(
                    userId = uid,
                    dateKey = dateKey,
                    count = safeCloudCount,
                    pendingSync = false,
                    isManualEdit = false,
                    updatedAtMillis = safeCloudUpdatedAt,
                    // R4-C9: a cloud-only day keeps the target the cloud recorded.
                    dailyTarget = safeCloudTarget,
                    // Fix 144 (Round 9 L3-P1-1): a pulled-down day is fully
                    // synced — its baseline is the cloud count.
                    lastSyncedCount = safeCloudCount
                )
            }
            // Round 16 Area A P3-3: saturate the LOCAL row
            // like the cloud side. A poisoned local count /
            // baseline (Long.MAX) overflowed
            // safeCloudCount + unsyncedTaps negative in the
            // rebase below (minOf(MAX, negative) = negative)
            // and survived uncapped in the keep-local
            // branches. Decisions + result use the capped
            // copy; -1 baseline (unknown) is preserved.
            val local = local.copy(
                count = local.count.coerceIn(0L, MAX_COUNT),
                lastSyncedCount = if (local.lastSyncedCount >= 0L) {
                    local.lastSyncedCount.coerceIn(0L, MAX_COUNT)
                } else {
                    -1L
                }
            )
            // R4-C9 + Round 7 Area A P2 (day-target adoption):
            // a metadata-pending local target is this device's
            // un-uploaded edit and stays; otherwise the cloud
            // target is adopted. Round 6 split the pending
            // flags so a tap-pending row stopped RE-UPLOADING
            // its stale target, but the row kept the stale
            // target locally forever — History judged the day
            // by it and every later sync re-compared against
            // it. Adopting the cloud target completes the split.
            val resolvedTarget = when {
                local.metadataPendingSync && local.dailyTarget > 0 ->
                    local.dailyTarget
                safeCloudTarget > 0 -> safeCloudTarget
                else -> local.dailyTarget
            }
            // Round 5 Area A P2: pending target metadata must
            // upload. A day whose only change was its dailyTarget
            // (count == baseline == cloud) had pendingSync cleared
            // by the equal-count branches below before the push
            // step, so the new target never reached the cloud and
            // the next pull reverted it.
            // Round 6 Area A P2: metadata-pending is its own
            // flag — a tap-pending day whose target differs from
            // a newer cloud target must not keep/re-upload the
            // stale target.
            val metadataPending = local.metadataPendingSync &&
                resolvedTarget > 0 && resolvedTarget != safeCloudTarget
            // Round 1 Area A (manual-correction resurrection): the baseline
            // says which cloud count this row already incorporates. If a
            // manual correction exists in the cloud and the cloud count
            // differs from that baseline, the correction is not yet
            // incorporated here — no matter what the timestamps say. A
            // tap on this phone after the correction (but before syncing
            // it) made local.updatedAtMillis newer than the correction
            // flag, so the timestamp rule below skipped the correction,
            // kept the pre-correction count, and the next delta push
            // resurrected the corrected-away amount. The same happened
            // when the correcting phone's clock ran behind. Rebase
            // instead: corrected cloud count + this row's unsynced taps
            // (count - baseline), baseline moves to the cloud count.
            val safeManualEditAt = boundedCloudMillis(cloudManualEditAtMillis)
            if (safeManualEditAt > 0L && !local.isManualEdit &&
                local.lastSyncedCount >= 0L && safeCloudCount != local.lastSyncedCount
            ) {
                val unsyncedTaps = (local.count - local.lastSyncedCount).coerceAtLeast(0L)
                return local.copy(
                    count = cappedDeltaFinalCount(safeCloudCount, unsyncedTaps),
                    pendingSync = unsyncedTaps > 0L || metadataPending,
                    isManualEdit = false,
                    dailyTarget = resolvedTarget,
                    lastSyncedCount = safeCloudCount,
                    metadataPendingSync = metadataPending
                )
            }
            // Fix 120 (Round 7 S-P2-1): a manual correction on another phone
            // wins over this phone's older count, even when smaller. The
            // flag is the correction's client time; it only wins when it is
            // newer than this row's last change and this row is not itself
            // a newer manual edit. The adopted row's timestamp is at least
            // the flag time, so the flag cannot win twice (no ping-pong).
            // Round 1 Area A (clock-skew variant): baseline == cloud count
            // means this row already incorporates the correction, so the
            // flag must never win again — with the correcting phone's
            // clock ahead, its flag time stays in this phone's future and
            // re-adopting the cloud count wiped every later tap.
            if (safeManualEditAt > 0L &&
                safeManualEditAt > local.updatedAtMillis &&
                !(local.lastSyncedCount >= 0L && local.lastSyncedCount == safeCloudCount) &&
                !(local.isManualEdit && local.updatedAtMillis > safeManualEditAt)
            ) {
                return local.copy(
                    count = safeCloudCount,
                    pendingSync = metadataPending,
                    isManualEdit = false,
                    updatedAtMillis = maxOf(local.updatedAtMillis, safeManualEditAt),
                    dailyTarget = resolvedTarget,
                    lastSyncedCount = safeCloudCount,
                    metadataPendingSync = metadataPending
                )
            }
            // Fix 144 (Round 9 L3-P1-1): a row holding taps this device
            // never pushed must never be overwritten by the cloud count —
            // the old maxOf merge adopted the cloud value and cleared
            // pendingSync, so the second phone's taps vanished with no
            // error and no trace. Keep the local count + pending flag;
            // the push step sends only the delta (count - baseline).
            // The baseline is lastSyncedCount, or the cloud count on
            // first run (migration: -1), so an unknown baseline never
            // invents a delta.
            val baseline = if (local.lastSyncedCount >= 0L) local.lastSyncedCount else safeCloudCount
            if (!local.isManualEdit && local.count > baseline) {
                return local.copy(
                    pendingSync = true,
                    dailyTarget = resolvedTarget
                )
            }
            val isToday = dateKey == todayDateKey
            return if (isToday) {
                // Today -> same rule as past days: the larger count wins; cloud NEVER overwrites local with a smaller number
                val resolved = maxOf(local.count, safeCloudCount)
                local.copy(
                    count = resolved,
                    pendingSync = local.count > safeCloudCount || metadataPending,
                    metadataPendingSync = metadataPending,
                    isManualEdit = false,
                    updatedAtMillis = if (safeCloudCount > local.count) maxOf(local.updatedAtMillis, safeCloudUpdatedAt) else local.updatedAtMillis,
                    dailyTarget = resolvedTarget,
                    lastSyncedCount = if (safeCloudCount > local.count) safeCloudCount else local.lastSyncedCount
                )
            } else {
                // Past days -> the larger count wins; cloud NEVER overwrites local with a smaller number
                when {
                    safeCloudCount > local.count -> local.copy(
                        count = safeCloudCount,
                        pendingSync = metadataPending,
                        isManualEdit = false,
                        updatedAtMillis = maxOf(local.updatedAtMillis, safeCloudUpdatedAt),
                        dailyTarget = resolvedTarget,
                        lastSyncedCount = safeCloudCount,
                        metadataPendingSync = metadataPending
                    )
                    local.count > safeCloudCount -> local.copy(
                        count = local.count,
                        pendingSync = true,
                        dailyTarget = resolvedTarget
                    )
                    else -> local.copy(
                        pendingSync = metadataPending,
                        isManualEdit = false,
                        dailyTarget = resolvedTarget,
                        lastSyncedCount = local.count,
                        metadataPendingSync = metadataPending
                    )
                }
            }
        }

        /**
         * Fix 186 (Lane B audit, 1 Dec): pure count resolution for a
         * custom counter, mirroring resolveDailyCountConflict — same
         * three rules, no name/target metadata (the merge loop owns
         * those). A manual correction on another phone wins when its
         * flag is newer than this row's last change; otherwise a row
         * holding taps this device never pushed keeps its local count +
         * pending flag (the push step sends only the delta), and in all
         * other cases the larger count wins and the cloud never
         * overwrites local with a smaller number.
         */
        data class ResolvedCustomCounterCount(
            val count: Long,
            val pendingSync: Boolean,
            val updatedAtMillis: Long,
            val lastSyncedCount: Long
        )

        fun resolveCustomCounterCount(
            local: CustomCounterEntity,
            cloudCount: Long,
            cloudUpdatedAtMillis: Long,
            cloudManualEditAtMillis: Long = 0L
        ): ResolvedCustomCounterCount {
            val safeCloudCount = cloudCount.coerceIn(0L, MAX_COUNT)
            val safeCloudUpdatedAt = boundedCloudMillis(cloudUpdatedAtMillis)
            val safeManualEditAt = boundedCloudMillis(cloudManualEditAtMillis)
            // Round 16 Area A P3-3: saturate local count /
            // baseline like the day resolver — Long.MAX
            // overflowed the rebase sum negative and
            // survived uncapped in keep-local branches.
            val local = local.copy(
                currentCount = local.currentCount
                    .coerceIn(0L, MAX_COUNT),
                lastSyncedCount = if (local.lastSyncedCount >= 0L) {
                    local.lastSyncedCount.coerceIn(0L, MAX_COUNT)
                } else {
                    -1L
                }
            )
            // Round 1 Area A (manual-correction resurrection), same rule
            // as days: a correction not yet incorporated (cloud count
            // differs from this row's baseline) rebases the row to the
            // corrected cloud count plus its unsynced taps, whatever the
            // timestamps say — a tap after the correction, or a
            // correcting clock running behind, must not resurrect the
            // corrected-away amount on the next delta push.
            if (safeManualEditAt > 0L && !local.isManualEdit &&
                local.lastSyncedCount >= 0L && safeCloudCount != local.lastSyncedCount
            ) {
                val unsyncedTaps = (local.currentCount - local.lastSyncedCount).coerceAtLeast(0L)
                return ResolvedCustomCounterCount(
                    count = cappedDeltaFinalCount(safeCloudCount, unsyncedTaps),
                    pendingSync = unsyncedTaps > 0L,
                    updatedAtMillis = local.updatedAtMillis,
                    lastSyncedCount = safeCloudCount
                )
            }
            // Fix 120 (Round 7 S-P2-1), same rule as days: a manual
            // correction on another phone wins over this row's older
            // count, even when smaller. Baseline == cloud count means
            // the correction is already incorporated (clock-ahead flag
            // must not wipe later taps).
            if (safeManualEditAt > 0L &&
                safeManualEditAt > local.updatedAtMillis &&
                !(local.lastSyncedCount >= 0L && local.lastSyncedCount == safeCloudCount) &&
                !(local.isManualEdit && local.updatedAtMillis > safeManualEditAt)
            ) {
                return ResolvedCustomCounterCount(
                    count = safeCloudCount,
                    pendingSync = false,
                    updatedAtMillis = maxOf(local.updatedAtMillis, safeManualEditAt),
                    lastSyncedCount = safeCloudCount
                )
            }
            // Fix 186: same guard as Fix 144's merge branch — a row
            // holding unsynced taps must never be overwritten by the
            // cloud count; the push step sends only the delta.
            val baseline = if (local.lastSyncedCount >= 0L) local.lastSyncedCount else safeCloudCount
            if (!local.isManualEdit && local.currentCount > baseline) {
                return ResolvedCustomCounterCount(
                    count = local.currentCount,
                    pendingSync = true,
                    updatedAtMillis = local.updatedAtMillis,
                    lastSyncedCount = local.lastSyncedCount
                )
            }
            return when {
                safeCloudCount > local.currentCount -> ResolvedCustomCounterCount(
                    count = safeCloudCount,
                    pendingSync = false,
                    updatedAtMillis = maxOf(local.updatedAtMillis, safeCloudUpdatedAt),
                    lastSyncedCount = safeCloudCount
                )
                local.currentCount > safeCloudCount -> ResolvedCustomCounterCount(
                    count = local.currentCount,
                    pendingSync = true,
                    updatedAtMillis = local.updatedAtMillis,
                    lastSyncedCount = local.lastSyncedCount
                )
                else -> ResolvedCustomCounterCount(
                    count = local.currentCount,
                    pendingSync = false,
                    updatedAtMillis = local.updatedAtMillis,
                    lastSyncedCount = local.currentCount
                )
            }
        }
    }
}
