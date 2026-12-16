package com.example.widget

import com.example.safeGetBoolean
import com.example.safeGetLong
import com.example.safeGetString

import android.content.Context
import com.example.data.local.AppDatabase
import com.example.sync.NetworkMonitor
import com.example.sync.SyncWorker
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.time.LocalDate

/** Round 14 Area A P3-1: unsynced-tap counter snapshot —
 *  the count plus the epoch it belongs to. A threshold
 *  reset (or an explicit reset / account switch) bumps
 *  the epoch, so a sync finishing afterwards cannot
 *  subtract its pre-reset snapshot from the NEW epoch's
 *  taps (the double-clear). */
data class UnsyncedTapSnapshot(
    val count: Long,
    val epoch: Long
)

data class WidgetCountsSnapshot(
    val userId: String,
    val todayCount: Long,
    val totalCount: Long,
    // Round 1 Area A: false when the tap was refused (no signed-in
    // user) so callers do not flash a count for a tap that never landed.
    val accepted: Boolean = true
)

/**
 * Shared persistence bridge ensuring the Home-Screen Widget, the Floating Counter Button,
 * and the main app all read and write to the exact same local Room database + auto-sync.
 */
object WidgetAndFloatingBridge {
    const val BATCH_SYNC_TAP_THRESHOLD = 100L
    // R3-P2-27: the fallback id for taps made before any sign-in. Counts
    // written under it were orphaned on sign-in (nothing migrates them), so
    // the write paths refuse to count under it — see incrementCountAndSync.
    const val FALLBACK_USER_ID = "local_default_user"
    // Round 16 Area A (owner auto-backup): cached widget
    // counts stay in this file and ARE auto-backed up,
    // like the Room database — counts durability is kept.
    // Round 20 Area A P3-8: the unsynced-tap counter moved
    // to the identity file below — it is per-account
    // session state, and restoring it ownerless onto a new
    // phone attributed the old phone's taps to whoever
    // signed in first. Identity /
    // session state (active uid, signed-out marker,
    // deletion guard) lives in IDENTITY_PREFS_NAME below,
    // which backup_rules.xml / data_extraction_rules.xml
    // EXCLUDE: a restored deletion guard would fence taps
    // on the new phone, a restored signed-out marker /
    // active uid would resurrect the old phone's session
    // identity before sign-in. Backup rules exclude whole
    // files, not keys, so the split is the only way to
    // exclude identity without losing counts.
    private const val PREFS_NAME = "one_crore_widget_floating_prefs"
    internal const val IDENTITY_PREFS_NAME =
        "one_crore_widget_identity_prefs"
    private const val KEY_IDENTITY_MIGRATED = "identity_migrated_v1"
    // P3-4: changed on every migration attempt so a retry
    // commit is never a no-change commit (which Android
    // may report as success without writing the map a
    // previous failed commit left unwritten).
    private const val KEY_IDENTITY_MIGRATED_AT = "identity_migrated_at"
    // Round 20 Area A P3-2: attempt stamps forcing real
    // writes on commit retries (a bare re-remove /
    // re-put of values commit() already updated in memory
    // is a no-change commit Android may report as success
    // without writing the map a failed commit left
    // unwritten).
    private const val KEY_IDENTITY_WRITE_ATTEMPT =
        "identity_write_attempt"
    private const val KEY_COUNTS_SCRUB_ATTEMPT =
        "counts_scrub_attempt"
    private const val KEY_ACTIVE_USER_ID = "active_user_id"
    private const val KEY_CACHED_TODAY_COUNT = "cached_today_count"
    private const val KEY_CACHED_TOTAL_COUNT = "cached_total_count"
    private const val KEY_CACHED_DATE_KEY = "cached_date_key"
    private const val KEY_CACHED_USER_ID = "cached_user_id"
    private const val KEY_SIGNED_OUT = "signed_out"
    private const val KEY_UNSYNCED_TAP_COUNT = "unsynced_tap_count"
    private const val KEY_UNSYNCED_TAP_EPOCH = "unsynced_tap_epoch"
    // Round 6 Area A P1: persisted account-deletion guard. The
    // ViewModel's in-memory flag never reached the widget /
    // floating pill / reminders — a widget tap during delete
    // resolved the still-signed-in Firebase uid and wrote a fresh
    // row under the account being wiped, and a reminder firing
    // mid-delete re-armed itself after cancelAll. The guard is
    // committed (not apply) so every entry point sees it, and it
    // expires so a process death mid-delete cannot wedge taps
    // forever (the delete itself is timeout-bounded well under
    // the expiry).
    private const val KEY_DELETING_USER_ID = "deleting_user_id"
    private const val KEY_DELETING_SINCE_MILLIS = "deleting_since_millis"
    // Round 21 Area A P3-2: attempt stamp forcing a real
    // write on deletion-guard clear retries (see
    // endAccountDeletion).
    private const val KEY_DELETING_CLEAR_ATTEMPT =
        "deleting_clear_attempt"
    const val DELETION_GUARD_EXPIRY_MILLIS = 10L * 60L * 1000L

    /**
     * Round 41 Area A F3: bounded stored-uid judge.
     * Real uids are <= 128 chars and every writer
     * stores them trimmed, but a corrupt mega value
     * in the identity prefs / DB-latest row / caller
     * override was trim-copied and then TRUSTED as
     * the counting identity (widget taps, pill,
     * reminders) on every read. Raw length is judged
     * BEFORE trim: over 128 or blank reads as absent
     * (null) — a mega value is never a real uid, so
     * the deletion guard's meaning for real uids is
     * unchanged. Pure for tests.
     * Round 49 Area A F1: length + non-blank was
     * not the uid shape — a separator / NUL /
     * control value ("a|b", "a/b", "a\u0000b")
     * within the cap passed as a phantom counting
     * identity: widget taps counted under a uid no
     * account owns and were lost, and
     * setActiveUserId took its signed-in branch for
     * it instead of the signed-out branch. The
     * trimmed value must now be the uid shape
     * itself (1..128 of [A-Za-z0-9_-], the same
     * shape the Firestore id judge uses; the
     * fallback id fits it too); a real uid, padded
     * or not, is kept trimmed exactly as before.
     */
    internal fun boundedUidOrNull(raw: String?): String? {
        if (raw == null || raw.length > 128) return null
        return raw.trim().takeIf { trimmed ->
            trimmed.isNotEmpty() && trimmed.all {
                it in 'a'..'z' || it in 'A'..'Z' ||
                    it in '0'..'9' || it == '_' || it == '-'
            }
        }
    }

    /**
     * Round 44 Area A F7 + Round 45 F4: next
     * unsynced-tap epoch, overflow-safe. A corrupt
     * Long.MAX epoch + 1 wrapped negative, read
     * back coerced to 0, and collided with an
     * ancient epoch-0 snapshot (subtract/record
     * then matched the wrong epoch); a corrupt
     * NEGATIVE epoch resetting to 1 collided the
     * same way with an ancient epoch-1 snapshot.
     * Normal epochs increment by 1; a corrupt epoch
     * (negative or at the top) resets to a
     * wall-clock seed — floored far above the
     * small epochs snapshots normally hold, so it
     * cannot collide with one — and increments
     * from there. Pure for tests ([resetSeed]
     * injectable).
     */
    internal fun nextUnsyncedTapEpoch(
        current: Long,
        resetSeed: Long = System.currentTimeMillis()
    ): Long = when {
        current in 0L until Long.MAX_VALUE - 1L ->
            current + 1L
        else -> {
            val seed = resetSeed.coerceIn(
                1_000_000_000_000L, Long.MAX_VALUE - 2L
            )
            if (seed == current) seed + 1L else seed
        }
    }
    // Round 7 Area A P1: the WHOLE delete (mutation wait +
    // group refresh/leaves + repository phases) runs inside
    // this budget, strictly under the guard expiry above —
    // per-phase timeouts alone summed past the expiry (wipe
    // chunks x attempts, one leave per group), so the guard
    // could expire mid-delete and taps/reminders resumed
    // under the account being wiped.
    const val DELETE_TOTAL_BUDGET_MILLIS = 7L * 60L * 1000L
    // Round 9 Area A P2: begin's wait for an in-flight tap
    // write is bounded — a wedged holder used to hang the
    // delete tap forever with the pending guard published.
    // A tap write is one short Room increment; 5s is generous.
    internal const val BEGIN_DELETION_WAIT_MILLIS = 5_000L

    // Round 7 Area A P2: check-write races. A bare
    // isDeletionInProgress check followed by a write let the
    // guard land between them (widget tap / cache / reminder
    // arming / pill start writing under the deleting uid).
    // Synchronous check+write sections run under this lock and
    // begin/end take it too; the suspend widget-tap write
    // runs under deletionWriteMutex, which begin waits for.
    internal val deletionGuardLock = Any()
    // Internal (not private) as a test seam: a test holds it to
    // prove the begin handoff below cannot be straddled.
    internal val deletionWriteMutex = Mutex()

    // Round 8 Area A P1 (guard lock handoff): begin used to
    // wait out the tap-write mutex FIRST and only then write
    // the persisted guard — between releasing the mutex and
    // committing the guard, a fresh tap could take the mutex,
    // check (no guard yet) and write under the deleting uid.
    // The pending uid is published under the guard lock BEFORE
    // the mutex wait and cleared only in the same lock
    // section that commits the persisted guard, so a tap's
    // check+write either lands wholly before the guard (and
    // is wiped with the account) or sees pending/persisted
    // and refuses. Guarded by deletionGuardLock.
    private var pendingDeletionUserId: String? = null

    /** Run a synchronous check+write section atomically
     *  against begin/endAccountDeletion. */
    internal fun <T> withDeletionGuardLock(block: () -> T): T =
        synchronized(deletionGuardLock, block)

    /**
     * Round 16 Area A: identity/session prefs (excluded
     * from auto-backup — see PREFS_NAME). One-time
     * migration from the old combined file: identity keys
     * are copied over and scrubbed from the counts file,
     * so the next auto-backup of the counts file carries
     * counts only. The scrub runs on every access while
     * stale keys remain (e.g. a restore of a pre-split
     * backup), never re-copying after migration.
     */
    // Round 19 Area A P3-4: false once an identity
    // migration commit has FAILED in this process.
    // commit() updates memory even when the disk write
    // fails, so the migrated flag reads true afterwards
    // while nothing is durable — the old code ignored
    // both commit results and scrubbed the counts file
    // anyway, deleting the only durable copy of the
    // identity keys (active uid / signed-out / deletion
    // guard). While this is false the scrub is held and
    // the identity commit is retried on every access;
    // process death before a success simply re-runs the
    // migration from the unscrubbed counts file.
    @Volatile
    private var identityMigrationDurable: Boolean? = null

    // Round 20 Area A P3-2: false once a setActiveUserId
    // identity commit, an unsynced-counter migration
    // commit, or a counts-file scrub commit has FAILED in
    // this process. commit() updates memory even when the
    // disk write fails, so the values read back fine while
    // nothing is durable; the next identityPrefs access
    // retries the write (stamped, so it really writes)
    // instead of trusting the in-memory copy.
    @Volatile
    private var identityWriteDurable: Boolean? = null
    @Volatile
    private var unsyncedMigrationDurable: Boolean? = null
    @Volatile
    private var countsScrubDurable: Boolean? = null
    // Round 21 Area A P3-2: uid whose deletion-guard
    // clear commit failed (end or expiry). commit()
    // dropped the guard from memory, so the prefs read
    // alone can no longer tell a clean release from a
    // failed one whose on-disk guard resurrects at
    // process death. While set, identityWriteDurable is
    // false and the next identityPrefs access retries
    // the stamped write; a success clears this.
    @Volatile
    private var deletionGuardClearPendingUid: String? = null

    /** P3-8 decision: a first sign-in with no previous
     *  active user and no cached-counts owner is ownerless
     *  — any standing unsynced-tap counter / cached counts
     *  (e.g. restored from another phone's backup) belong
     *  to nobody provable and must clear instead of being
     *  attributed to this user. */
    internal fun ownerlessFirstSignIn(
        previousUserId: String?,
        cachedOwner: String?
    ): Boolean = previousUserId.isNullOrBlank() &&
        cachedOwner.isNullOrBlank()

    /** Scrub the counts file only once the identity copy
     *  is durable: already migrated in an earlier process
     *  (no commit attempted, none known failed), or this
     *  access's identity commit succeeded. */
    internal fun identityScrubAllowed(
        alreadyMigrated: Boolean,
        identityCommitSucceeded: Boolean?
    ): Boolean = identityCommitSucceeded ?: alreadyMigrated

    private fun identityPrefs(
        context: Context
    ): android.content.SharedPreferences =
        synchronized(deletionGuardLock) {
            val appContext = context.applicationContext
            val identity = appContext.getSharedPreferences(
                IDENTITY_PREFS_NAME, Context.MODE_PRIVATE
            )
            val counts = appContext.getSharedPreferences(
                PREFS_NAME, Context.MODE_PRIVATE
            )
            val identityKeys = listOf(
                KEY_ACTIVE_USER_ID, KEY_SIGNED_OUT,
                KEY_DELETING_USER_ID, KEY_DELETING_SINCE_MILLIS,
                KEY_CACHED_USER_ID
            )
            val alreadyMigrated =
                identity.safeGetBoolean(KEY_IDENTITY_MIGRATED, false)
            var identityCommitSucceeded: Boolean? = null
            if (!alreadyMigrated) {
                val editor = identity.edit()
                boundedUidOrNull(
                    counts.safeGetString(KEY_ACTIVE_USER_ID, null)
                )?.let {
                    editor.putString(KEY_ACTIVE_USER_ID, it)
                }
                if (counts.contains(KEY_SIGNED_OUT)) {
                    editor.putBoolean(
                        KEY_SIGNED_OUT,
                        counts.safeGetBoolean(KEY_SIGNED_OUT, false)
                    )
                }
                boundedUidOrNull(
                    counts.safeGetString(KEY_DELETING_USER_ID, null)
                )?.let {
                    editor.putString(KEY_DELETING_USER_ID, it)
                }
                boundedUidOrNull(
                    counts.safeGetString(KEY_CACHED_USER_ID, null)
                )?.let {
                    editor.putString(KEY_CACHED_USER_ID, it)
                }
                if (counts.contains(KEY_DELETING_SINCE_MILLIS)) {
                    editor.putLong(
                        KEY_DELETING_SINCE_MILLIS,
                        counts.safeGetLong(KEY_DELETING_SINCE_MILLIS, 0L)
                    )
                }
                editor.putBoolean(KEY_IDENTITY_MIGRATED, true)
                editor.putLong(
                    KEY_IDENTITY_MIGRATED_AT, System.nanoTime()
                )
                // Identity first, scrub second: a crash between
                // them re-scrubs next access, never loses the
                // guard/marker. P3-4: the commit result gates
                // the scrub — a failed commit leaves the
                // counts copy as the only durable one.
                identityCommitSucceeded = editor.commit()
                identityMigrationDurable = identityCommitSucceeded
            } else if (identityMigrationDurable == false) {
                // P3-4 retry: an earlier commit failed, so
                // memory says migrated but disk may not.
                // Re-commit the identity values now standing
                // (memory is authoritative in-process) and
                // keep holding the scrub until one succeeds.
                val retry = identity.edit()
                boundedUidOrNull(
                    identity.safeGetString(KEY_ACTIVE_USER_ID, null)
                )?.let {
                    retry.putString(KEY_ACTIVE_USER_ID, it)
                }
                if (identity.contains(KEY_SIGNED_OUT)) {
                    retry.putBoolean(
                        KEY_SIGNED_OUT,
                        identity.safeGetBoolean(KEY_SIGNED_OUT, false)
                    )
                }
                boundedUidOrNull(
                    identity.safeGetString(KEY_DELETING_USER_ID, null)
                )?.let {
                    retry.putString(KEY_DELETING_USER_ID, it)
                }
                boundedUidOrNull(
                    identity.safeGetString(KEY_CACHED_USER_ID, null)
                )?.let {
                    retry.putString(KEY_CACHED_USER_ID, it)
                }
                if (identity.contains(KEY_DELETING_SINCE_MILLIS)) {
                    retry.putLong(
                        KEY_DELETING_SINCE_MILLIS,
                        identity.safeGetLong(KEY_DELETING_SINCE_MILLIS, 0L)
                    )
                }
                retry.putBoolean(KEY_IDENTITY_MIGRATED, true)
                retry.putLong(
                    KEY_IDENTITY_MIGRATED_AT, System.nanoTime()
                )
                identityCommitSucceeded = retry.commit()
                identityMigrationDurable = identityCommitSucceeded
            }
            // P3-2: a failed setActiveUserId identity
            // commit retries on access — re-commit every
            // identity value now standing (memory is
            // authoritative in-process) with a fresh stamp
            // so the editor really writes.
            if (identityWriteDurable == false) {
                val retry = identity.edit()
                for ((key, value) in identity.all) {
                    when (value) {
                        is String -> retry.putString(key, value)
                        is Boolean -> retry.putBoolean(key, value)
                        is Long -> retry.putLong(key, value)
                        is Int -> retry.putInt(key, value)
                        is Float -> retry.putFloat(key, value)
                    }
                }
                retry.putLong(
                    KEY_IDENTITY_WRITE_ATTEMPT,
                    System.nanoTime()
                )
                identityWriteDurable = retry.commit()
                if (identityWriteDurable == true) {
                    // The retry flushed the whole identity
                    // map, guard removal included.
                    deletionGuardClearPendingUid = null
                }
            }
            // P3-8: unsynced-tap counter lives in this
            // backup-excluded identity file now. Migrate a
            // standing counts-file copy once: with a known
            // owner (active / cached) the count carries
            // over; ownerless (restored backup, identity
            // fresh) it is dropped and the epoch bumped, so
            // no snapshot from the old phone can subtract
            // from this phone's taps. The counts copy is
            // scrubbed only once the identity copy is
            // durable (P3-2 commit honouring).
            val unsyncedKeys = listOf(
                KEY_UNSYNCED_TAP_COUNT, KEY_UNSYNCED_TAP_EPOCH
            )
            if (unsyncedKeys.any { counts.contains(it) }) {
                if (!identity.contains(KEY_UNSYNCED_TAP_COUNT)) {
                    val owner = boundedUidOrNull(
                        identity.safeGetString(
                            KEY_ACTIVE_USER_ID, null
                        )
                    ) ?: boundedUidOrNull(
                        identity.safeGetString(
                            KEY_CACHED_USER_ID, null
                        )
                    )
                    val migrate = identity.edit()
                    migrate.putLong(
                        KEY_UNSYNCED_TAP_COUNT,
                        if (owner == null) {
                            0L
                        } else {
                            counts.safeGetLong(
                                KEY_UNSYNCED_TAP_COUNT, 0L
                            ).coerceAtLeast(0L)
                        }
                    )
                    migrate.putLong(
                        KEY_UNSYNCED_TAP_EPOCH,
                        // Round 44 Area A F7:
                        // overflow-safe bump.
                        if (owner == null) {
                            nextUnsyncedTapEpoch(
                                counts.safeGetLong(
                                    KEY_UNSYNCED_TAP_EPOCH, 0L
                                )
                            )
                        } else {
                            counts.safeGetLong(
                                KEY_UNSYNCED_TAP_EPOCH, 0L
                            ).coerceAtLeast(0L)
                        }
                    )
                    migrate.putLong(
                        KEY_IDENTITY_WRITE_ATTEMPT,
                        System.nanoTime()
                    )
                    unsyncedMigrationDurable =
                        migrate.commit()
                } else if (unsyncedMigrationDurable == false) {
                    val retry = identity.edit()
                    retry.putLong(
                        KEY_UNSYNCED_TAP_COUNT,
                        identity.safeGetLong(
                            KEY_UNSYNCED_TAP_COUNT, 0L
                        )
                    )
                    retry.putLong(
                        KEY_UNSYNCED_TAP_EPOCH,
                        identity.safeGetLong(
                            KEY_UNSYNCED_TAP_EPOCH, 0L
                        )
                    )
                    retry.putLong(
                        KEY_IDENTITY_WRITE_ATTEMPT,
                        System.nanoTime()
                    )
                    unsyncedMigrationDurable =
                        retry.commit()
                }
            }
            // P3-2: scrub commit honoured + retried on
            // access. The old code ignored the result:
            // commit() removed the identity keys from
            // memory even when the disk write failed, so
            // the contains check never fired again and the
            // backed-up counts file kept the identity keys
            // (and, now, the unsynced counter) on disk.
            val scrubKeys = buildList {
                if (identityScrubAllowed(
                        alreadyMigrated, identityCommitSucceeded
                    )
                ) {
                    addAll(identityKeys)
                }
                if (unsyncedMigrationDurable != false) {
                    addAll(unsyncedKeys)
                }
            }
            if (scrubKeys.isNotEmpty() &&
                (scrubKeys.any { counts.contains(it) } ||
                    countsScrubDurable == false)
            ) {
                val scrub = counts.edit()
                scrubKeys.forEach { scrub.remove(it) }
                scrub.putLong(
                    KEY_COUNTS_SCRUB_ATTEMPT,
                    System.nanoTime()
                )
                countsScrubDurable = scrub.commit()
            }
            identity
        }

    fun beginAccountDeletion(
        context: Context,
        userId: String,
        // Round 16 Area A P2-1 test seam: bounded tap-mutex
        // wait (production default unchanged).
        waitMillis: Long = 5_000L // BEGIN_DELETION_WAIT_MILLIS
    ) {
        // P3-7: a padded uid is the same identity —
        // store/compare trimmed everywhere, or the guard
        // fences nobody (checks compare trimmed uids)
        // and endAccountDeletion cannot clear its own.
        val cleanUserId = boundedUidOrNull(userId).orEmpty()
        synchronized(deletionGuardLock) {
            pendingDeletionUserId = cleanUserId
        }
        try {
            // Wait out an in-flight widget-tap write (a short Room
            // increment on IO) so its check+write cannot straddle
            // the guard. The holder never needs the main thread.
            // A tap starting during the wait sees the pending uid
            // above and refuses instead of queueing a write.
            val settled = runBlocking {
                withTimeoutOrNull(waitMillis) {
                    deletionWriteMutex.withLock { }
                    true
                }
            } ?: false
            if (!settled) {
                throw IllegalStateException(
                    "Account deletion could not start — please try again."
                )
            }
            synchronized(deletionGuardLock) {
                // Round 9 Area A P2: commit() result honoured —
                // a failed commit meant NO persisted guard while
                // the delete proceeded as if widget/reminder/
                // background paths were fenced. Fail the begin
                // so the caller aborts before anything destructive.
                val committed = identityPrefs(context)
                    .edit()
                    .putString(KEY_DELETING_USER_ID, cleanUserId)
                    .putLong(KEY_DELETING_SINCE_MILLIS, System.currentTimeMillis())
                    .commit()
                if (!committed) {
                    throw IllegalStateException(
                        "Account deletion could not start — please try again."
                    )
                }
                if (pendingDeletionUserId == cleanUserId) {
                    pendingDeletionUserId = null
                }
            }
        } catch (e: Throwable) {
            // Round 16 Area A P2-1: a failed begin committed
            // NOTHING persisted (mutex-wait timeout / commit
            // failure are both pre-commit), so any persisted
            // guard still standing is PRE-EXISTING (an
            // earlier landing-unknown delete) and must not
            // be cleared here or by the caller. Only this
            // begin's own pending uid is withdrawn — the
            // old code kept it when a same-uid guard already
            // stood, wedging taps on a pending uid with no
            // expiry even after that guard expired.
            synchronized(deletionGuardLock) {
                if (pendingDeletionUserId == cleanUserId) {
                    pendingDeletionUserId = null
                }
            }
            throw e
        }
    }

    /**
     * Clears the guard. Returns false when the persisted clear
     * could not be committed (after one retry) — the guard then
     * stands until its expiry, which callers must not mistake
     * for a clean release. Round 9 Area A P2: the commit()
     * result used to be ignored here too.
     */
    fun endAccountDeletion(context: Context, userId: String): Boolean {
        return synchronized(deletionGuardLock) {
            // P3-7: padded uid clears its own guard.
            val cleanUserId = boundedUidOrNull(userId).orEmpty()
            if (boundedUidOrNull(pendingDeletionUserId) ==
                cleanUserId && cleanUserId.isNotEmpty()
            ) {
                pendingDeletionUserId = null
            }
            val prefs = identityPrefs(context)
            val storedUid = boundedUidOrNull(
                prefs.safeGetString(KEY_DELETING_USER_ID, null)
            )
            // P3-2: no guard in memory is a clean release
            // only when no earlier clear for this uid is
            // still undurable — that failed commit dropped
            // the guard from memory while the on-disk copy
            // stands, and the old bare re-remove retry was
            // a no-change commit that could report a false
            // true without ever writing. Every attempt
            // carries a fresh stamp (a real write), the
            // result is honoured, and a still-failing
            // clear is remembered + retried on the next
            // identity access (identityWriteDurable).
            if (storedUid != cleanUserId &&
                deletionGuardClearPendingUid != cleanUserId
            ) {
                return@synchronized true
            }
            if (storedUid != null && storedUid != cleanUserId) {
                // A different account's guard stands; this
                // uid's clear is not ours to force.
                return@synchronized true
            }
            fun clearOnce(): Boolean = prefs.edit()
                .remove(KEY_DELETING_USER_ID)
                .remove(KEY_DELETING_SINCE_MILLIS)
                .putLong(
                    KEY_DELETING_CLEAR_ATTEMPT,
                    System.nanoTime()
                )
                .commit()
            val cleared = clearOnce() || clearOnce()
            if (cleared) {
                if (deletionGuardClearPendingUid ==
                    cleanUserId
                ) {
                    deletionGuardClearPendingUid = null
                }
            } else {
                deletionGuardClearPendingUid = cleanUserId
                identityWriteDurable = false
            }
            cleared
        }
    }

    /** The uid whose deletion is in progress, or null. An expired
     *  guard (process died mid-delete) clears itself. */
    fun deletingUserId(
        context: Context,
        nowMillis: Long = System.currentTimeMillis()
    ): String? = synchronized(deletionGuardLock) {
        // A begin still waiting out the tap-write mutex counts
        // as deleting from the instant it was published.
        boundedUidOrNull(pendingDeletionUserId)
            ?.let { return@synchronized it }
        val prefs = identityPrefs(context)
        val uid = boundedUidOrNull(
            prefs.safeGetString(KEY_DELETING_USER_ID, null)
        ) ?: return@synchronized null
        val since = prefs.safeGetLong(KEY_DELETING_SINCE_MILLIS, 0L)
        if (since <= 0L || nowMillis - since > DELETION_GUARD_EXPIRY_MILLIS) {
            // P3-2: expiry clear is stamped + honoured
            // like endAccountDeletion — the old commit
            // result was ignored, so a failed clear left
            // the on-disk guard to resurrect at process
            // death (and fence again if the clock moved
            // back inside the expiry window). The guard
            // is expired either way, so null stands; a
            // still-failing clear retries on the next
            // identity access.
            fun clearOnce(): Boolean = prefs.edit()
                .remove(KEY_DELETING_USER_ID)
                .remove(KEY_DELETING_SINCE_MILLIS)
                .putLong(
                    KEY_DELETING_CLEAR_ATTEMPT,
                    System.nanoTime()
                )
                .commit()
            if (!clearOnce() && !clearOnce()) {
                deletionGuardClearPendingUid = uid
                identityWriteDurable = false
            } else if (deletionGuardClearPendingUid == uid) {
                deletionGuardClearPendingUid = null
            }
            return@synchronized null
        }
        uid
    }

    fun isDeletionInProgress(context: Context, userId: String? = null): Boolean {
        val deleting = deletingUserId(context) ?: return false
        // P3-7: padded uid is the same identity; a blank
        // uid names nobody, so it matches no guard (the
        // null form still asks "any deletion?").
        return userId == null ||
            boundedUidOrNull(userId) == deleting
    }

    private val bridgeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Round 3 Area A P2-7: widget/floating identity must match the
    // signed-in Firebase user. Stored prefs / DB-latest / a caller
    // override were trusted blindly — after a sign-out that missed
    // the prefs clear (or an account switch), taps counted under the
    // previous uid and could never sync (or resurrected its data).
    // Firebase currentUser persists offline, so a null user with
    // Auth available means signed out. Auth unavailable (not yet
    // initialized) falls back to the stored id, as before.
    internal data class FirebaseIdentity(val authAvailable: Boolean, val uid: String?)

    internal fun firebaseIdentity(): FirebaseIdentity = try {
        FirebaseIdentity(
            true,
            boundedUidOrNull(
                Firebase.auth.currentUser?.uid
            )
        )
    } catch (_: Exception) {
        FirebaseIdentity(false, null)
    }

    /**
     * Pure identity resolution: returns the uid taps may count under,
     * or [FALLBACK_USER_ID] to refuse. An override that disagrees
     * with the signed-in user refuses (caller expected someone else);
     * a stale stored id is replaced by the signed-in uid.
     */
    internal fun verifiedUserId(
        override: String?,
        stored: String?,
        identity: FirebaseIdentity,
        signedOut: Boolean
    ): String {
        // Round 15 Area A P2-4: the signed-out marker wins
        // even while Firebase still reports the uid — the
        // sign-out credential-clear window (setActiveUserId
        // (null) lands first, auth sign-out after). The
        // marker was only honoured when auth was
        // unavailable, so a widget tap in that window
        // counted under the account being signed out.
        // hasRealUserId already ordered it this way.
        if (signedOut) return FALLBACK_USER_ID
        val cleanOverride = boundedUidOrNull(override)
        if (identity.authAvailable) {
            val firebaseUid = boundedUidOrNull(identity.uid)
                ?: return FALLBACK_USER_ID
            if (cleanOverride != null && cleanOverride != firebaseUid) {
                return FALLBACK_USER_ID
            }
            return firebaseUid
        }
        if (signedOut) return FALLBACK_USER_ID
        return cleanOverride ?: boundedUidOrNull(stored)
            ?: FALLBACK_USER_ID
    }

    /**
     * Round 16 Area A P2-2: is [userId] (resolved before
     * the tap queued on deletionWriteMutex) still the
     * identity taps may count under NOW, inside the
     * mutex? A sign-out (signed-out marker / auth uid
     * gone) or account switch (auth uid / stored active
     * uid changed) landing while the tap waited must
     * refuse the write — the old in-mutex check only
     * re-checked the deletion guard, so the tap wrote
     * under the previous account. Auth unavailable
     * (early boot) falls back to the stored active uid,
     * mirroring verifiedUserId.
     */
    internal fun widgetTapIdentityStillValid(
        userId: String,
        identity: FirebaseIdentity,
        signedOut: Boolean,
        storedActiveUserId: String?
    ): Boolean {
        if (signedOut) return false
        val cleanUserId = boundedUidOrNull(userId)
            ?: return false
        if (cleanUserId == FALLBACK_USER_ID) {
            return false
        }
        if (identity.authAvailable) {
            return boundedUidOrNull(identity.uid) == cleanUserId
        }
        return boundedUidOrNull(storedActiveUserId) == cleanUserId
    }

    fun setActiveUserId(context: Context, userId: String?) =
        synchronized(deletionGuardLock) { setActiveUserIdLocked(context, userId) }

    private fun setActiveUserIdLocked(context: Context, userId: String?) {
        // Round 16 Area A: identity keys go to the
        // backup-excluded identity file; cached counts stay
        // in the backed-up counts file. Identity commits
        // FIRST (the signed-out marker / new active uid is
        // durable before the counts clear lands).
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val identity = identityPrefs(context)
        // Round 1 Area A: the cached counts belong to one user. Sign-out
        // (userId == null, called from the sign-out path) and switching
        // accounts must clear them — the widget kept showing the
        // previous user's today/total after sign-out, and the next user
        // inherited them until the first refresh landed. The unsynced
        // tap counter is per-user too. KEY_SIGNED_OUT also stops
        // resolveUserId's database fallback from resurrecting the
        // signed-out user (their profile row is still in Room).
        // P3-7: a blank stored active uid is no owner at
        // all — the old raw compare treated "   " as a
        // different previous user and cleared the cached
        // counts even when the cached owner WAS this
        // user; a padded previous/cached uid likewise
        // cleared its own cache. Trim, blank = absent.
        val previousUserId = boundedUidOrNull(
            identity.safeGetString(KEY_ACTIVE_USER_ID, null)
        )
        val editor = prefs.edit()
        val identityEditor = identity.edit()
        if (boundedUidOrNull(userId) == null) {
            identityEditor.remove(KEY_ACTIVE_USER_ID)
            identityEditor.putBoolean(KEY_SIGNED_OUT, true)
            clearCachedCounts(identity, editor, identityEditor)
        } else {
            val trimmed = boundedUidOrNull(userId)!!
            identityEditor.putString(KEY_ACTIVE_USER_ID, trimmed)
            identityEditor.remove(KEY_SIGNED_OUT)
            // Round 2 Area A P2-6: also clear when there was no stored
            // active user but a cache owned by someone else exists
            // (sign-out cleared the active id in an older build, or
            // the cache outlived it) — getCachedCounts already hid
            // it, but it must not survive to be re-attributed.
            val cachedOwner = boundedUidOrNull(
                identity.safeGetString(KEY_CACHED_USER_ID, null)
            )
            // P3-8: ownerless first sign-in (no previous
            // active user, no cached owner — e.g. counts
            // restored from another phone) clears too: a
            // standing unsynced-tap counter there belongs
            // to nobody provable, not to this user.
            if ((previousUserId != null && previousUserId != trimmed) ||
                (cachedOwner != null && cachedOwner != trimmed) ||
                ownerlessFirstSignIn(previousUserId, cachedOwner)
            ) {
                clearCachedCounts(identity, editor, identityEditor)
            }
        }
        // P3-2: honour the identity commit. A failed
        // commit updated memory only — the signed-out
        // marker / new active uid was not durable, and
        // nothing retried it. The stamp forces a real
        // write; a failure is remembered and retried on
        // the next identityPrefs access.
        identityEditor.putLong(
            KEY_IDENTITY_WRITE_ATTEMPT, System.nanoTime()
        )
        identityWriteDurable = identityEditor.commit()
        editor.apply()
    }

    private fun clearCachedCounts(
        identity: android.content.SharedPreferences,
        editor: android.content.SharedPreferences.Editor,
        identityEditor: android.content.SharedPreferences.Editor
    ) {
        editor.remove(KEY_CACHED_TODAY_COUNT)
        editor.remove(KEY_CACHED_TOTAL_COUNT)
        editor.remove(KEY_CACHED_DATE_KEY)
        // Cache owner is widget identity: excluded file.
        identityEditor.remove(KEY_CACHED_USER_ID)
        // P3-8: unsynced-tap counter is identity-file
        // state now (backup-excluded).
        identityEditor.putLong(KEY_UNSYNCED_TAP_COUNT, 0L)
        // P3-1: a new epoch — a sync snapshot from before
        // the account switch must not subtract from the
        // next account's taps.
        identityEditor.putLong(
            KEY_UNSYNCED_TAP_EPOCH,
            // Round 44 Area A F7: overflow-safe.
            nextUnsyncedTapEpoch(
                identity.safeGetLong(KEY_UNSYNCED_TAP_EPOCH, 0L)
            )
        )
    }

    fun getStoredActiveUserId(context: Context): String? =
        boundedUidOrNull(
            identityPrefs(context)
                .safeGetString(KEY_ACTIVE_USER_ID, null)
        )

    // Round 7 Area C (P2): the explicit signed-out marker
    // setActiveUserId(null) writes — distinct from "Firebase auth
    // not restored yet at boot" (currentUser null, flag unset,
    // stored uid present). Scheduled-announcement dispatch/clear
    // decisions key off this flag so a boot-time transient never
    // wipes a signed-in user's schedule.
    fun isSignedOut(context: Context): Boolean =
        identityPrefs(context).safeGetBoolean(KEY_SIGNED_OUT, false)

    // Round 12 Area A P3-9: the unsynced-tap counter is
    // read-modify-written under deletionGuardLock (the same
    // lock cacheLatestCounts / setActiveUserId use) — bare
    // prefs RMW lost concurrent widget taps and a stale
    // writer could resurrect the count after a threshold
    // reset, delaying/duplicating the batch sync.
    fun getUnsyncedTapCount(context: Context): Long =
        unsyncedTapSnapshot(context).count

    /** P3-1: count + epoch, read atomically under the lock. */
    fun unsyncedTapSnapshot(context: Context): UnsyncedTapSnapshot =
        synchronized(deletionGuardLock) {
            // P3-8: identity file (backup-excluded).
            val prefs = identityPrefs(context)
            UnsyncedTapSnapshot(
                count = prefs.safeGetLong(KEY_UNSYNCED_TAP_COUNT, 0L)
                    .coerceAtLeast(0L),
                epoch = prefs.safeGetLong(KEY_UNSYNCED_TAP_EPOCH, 0L)
                    .coerceAtLeast(0L)
            )
        }

    fun resetUnsyncedTapCount(context: Context) {
        synchronized(deletionGuardLock) {
            val prefs = identityPrefs(context)
            prefs.edit()
                .putLong(KEY_UNSYNCED_TAP_COUNT, 0L)
                // P3-1: new epoch (see UnsyncedTapSnapshot).
                // Round 44 Area A F7: overflow-safe.
                .putLong(
                    KEY_UNSYNCED_TAP_EPOCH,
                    nextUnsyncedTapEpoch(
                        prefs.safeGetLong(
                            KEY_UNSYNCED_TAP_EPOCH, 0L
                        )
                    )
                )
                .apply()
        }
    }

    /**
     * Round 13 Area A P3-2: a successful sync clears only the
     * taps that were in its snapshot. Zeroing the counter
     * also wiped taps that landed DURING the sync, delaying
     * their batch flush by a full threshold.
     * Round 14 Area A P3-1: subtract only within the
     * snapshot's epoch. If the threshold reset fired during
     * the sync, it already cleared the snapshot's taps and
     * the counter now holds post-reset taps — subtracting
     * the snapshot again (double-clear) wiped those too,
     * delaying their batch by a full threshold.
     */
    internal fun subtractUnsyncedTaps(
        context: Context,
        snapshot: UnsyncedTapSnapshot
    ) {
        if (snapshot.count <= 0L) return
        synchronized(deletionGuardLock) {
            val prefs = identityPrefs(context)
            val epoch = prefs.safeGetLong(KEY_UNSYNCED_TAP_EPOCH, 0L)
                .coerceAtLeast(0L)
            if (epoch != snapshot.epoch) return
            val current = prefs.safeGetLong(KEY_UNSYNCED_TAP_COUNT, 0L)
                .coerceAtLeast(0L)
            prefs.edit()
                .putLong(
                    KEY_UNSYNCED_TAP_COUNT,
                    (current - snapshot.count).coerceAtLeast(0L)
                )
                .apply()
        }
    }

    /** Legacy amount-only subtract (current epoch). New
     *  callers snapshot first and use the epoch form. */
    internal fun subtractUnsyncedTaps(context: Context, amount: Long) {
        if (amount <= 0L) return
        val epoch = unsyncedTapSnapshot(context).epoch
        subtractUnsyncedTaps(
            context, UnsyncedTapSnapshot(amount, epoch)
        )
    }

    /**
     * P3-1: next counter state for one tap. A negative
     * stored value (corrupt prefs) coerces to 0 first —
     * the old raw +1 kept the counter negative and the
     * threshold (and its batch sync) receded by that
     * many taps. An over-threshold stored value reaches
     * the threshold on this tap instead of overflowing
     * or counting past it forever.
     * Returns (newCount, thresholdReached).
     */
    internal fun nextUnsyncedTapState(
        current: Long
    ): Pair<Long, Boolean> {
        val next = current.coerceIn(0L, BATCH_SYNC_TAP_THRESHOLD - 1L) + 1L
        return if (next >= BATCH_SYNC_TAP_THRESHOLD) {
            0L to true
        } else {
            next to false
        }
    }

    /**
     * Atomically count one unsynced tap. Returns true when
     * the batch threshold was reached (counter reset to 0
     * in a new epoch, caller should sync now).
     */
    internal fun recordUnsyncedTap(context: Context): Boolean =
        synchronized(deletionGuardLock) {
            val prefs = identityPrefs(context)
            val (next, reached) = nextUnsyncedTapState(
                prefs.safeGetLong(KEY_UNSYNCED_TAP_COUNT, 0L)
            )
            val editor = prefs.edit()
                .putLong(KEY_UNSYNCED_TAP_COUNT, next)
            if (reached) {
                editor.putLong(
                    KEY_UNSYNCED_TAP_EPOCH,
                    // Round 44 Area A F7: overflow-safe.
                    nextUnsyncedTapEpoch(
                        prefs.safeGetLong(
                            KEY_UNSYNCED_TAP_EPOCH, 0L
                        )
                    )
                )
            }
            editor.apply()
            reached
        }

    /**
     * Round 17 Area A P3-2: record a tap only for the
     * account/epoch it was written under. The post-write
     * record in incrementCountAndSync was unbound: an
     * account switch (or sign-out) landing between the
     * Room write and the record incremented the NEW
     * account's counter — its batch threshold then fired
     * early / a threshold reset cleared taps that were
     * never its own — and triggered a sync for the wrong
     * uid. The epoch captured inside the write mutex plus
     * the uid/signed-out/deletion re-check under the
     * guard lock (the same lock setActiveUserId takes)
     * make the record atomic against a switch. False =
     * not recorded (the tap itself already landed in Room
     * under its own uid; only the batch counter skips it,
     * and the unconditional SyncWorker enqueue still
     * carries it).
     */
    internal fun recordUnsyncedTapForUser(
        context: Context,
        userId: String,
        expectedEpoch: Long
    ): Boolean = synchronized(deletionGuardLock) {
        val cleanUserId = boundedUidOrNull(userId)
            ?: return@synchronized false
        if (cleanUserId == FALLBACK_USER_ID) {
            return@synchronized false
        }
        if (isSignedOut(context) ||
            isDeletionInProgress(context, cleanUserId) ||
            getStoredActiveUserId(context) != cleanUserId
        ) {
            return@synchronized false
        }
        val prefs = identityPrefs(context)
        val epoch = prefs.safeGetLong(KEY_UNSYNCED_TAP_EPOCH, 0L)
            .coerceAtLeast(0L)
        if (epoch != expectedEpoch) return@synchronized false
        // Same atomic RMW as recordUnsyncedTap, inlined so
        // the checks and the write share one lock section.
        val (next, reached) = nextUnsyncedTapState(
            prefs.safeGetLong(KEY_UNSYNCED_TAP_COUNT, 0L)
        )
        val editor = prefs.edit()
            .putLong(KEY_UNSYNCED_TAP_COUNT, next)
        if (reached) {
            // Round 44 Area A F7: overflow-safe.
            editor.putLong(
                KEY_UNSYNCED_TAP_EPOCH,
                nextUnsyncedTapEpoch(epoch)
            )
        }
        editor.apply()
        reached
    }

    fun cacheLatestCounts(
        context: Context,
        todayCount: Long,
        totalCount: Long,
        dateKey: String = LocalDate.now().toString(),
        // Round 1 Area A: the cache is keyed by its owner. Callers that
        // resolved a user pass it; the rest fall back to the stored
        // active user. With no owner the counts are not cached at all —
        // anonymous counts would leak to whoever signs in next.
        userId: String? = null
    ) = synchronized(deletionGuardLock) {
        cacheLatestCountsLocked(context, todayCount, totalCount, dateKey, userId)
    }

    private fun cacheLatestCountsLocked(
        context: Context,
        todayCount: Long,
        totalCount: Long,
        dateKey: String,
        userId: String?
    ) {
        if (boundedUidOrNull(userId) == FALLBACK_USER_ID) return
        // Round 6 Area A P1: never cache counts for the account
        // being deleted — the widget would keep showing them.
        if (isDeletionInProgress(
                context, boundedUidOrNull(userId)
            )
        ) return
        val explicitOwner = boundedUidOrNull(userId)
        val activeUserId = getStoredActiveUserId(context)
        // Round 2 Area A P2-6: counts resolved for a user who is no
        // longer the active user (account switched / signed out
        // while the read was in flight) must not be cached — they
        // rendered as the new user's counts. Signed-out (no active
        // user) caches nothing either.
        // P3-7: a blank/absent active uid does not block
        // an explicit owner (early boot / restored
        // identity where only the cached owner stands) —
        // the signed-out marker still blocks, and the
        // Firebase check below still binds the owner.
        if (explicitOwner != null && activeUserId != null &&
            explicitOwner != activeUserId
        ) return
        if (isSignedOut(context)) return
        val ownerId = explicitOwner ?: activeUserId ?: return
        // Round 3 Area A P2-7: never cache counts for a user who is
        // not the signed-in Firebase user.
        val identity = firebaseIdentity()
        if (identity.authAvailable && identity.uid != ownerId) return
        // Counts in the backed-up file, cache owner in
        // the backup-excluded identity file.
        identityPrefs(context).edit()
            .putString(KEY_CACHED_USER_ID, ownerId)
            .apply()
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(
                KEY_CACHED_TODAY_COUNT,
                com.example.boundedDisplayCount(todayCount)
            )
            // Round 44 Area A F6: total clamped to
            // the sane bound on write (and read).
            .putLong(
                KEY_CACHED_TOTAL_COUNT,
                com.example.boundedDisplayTotal(totalCount)
            )
            .putString(KEY_CACHED_DATE_KEY, dateKey)
            .apply()
    }

    fun getCachedCounts(
        context: Context,
        todayKey: String = LocalDate.now().toString()
    ): Pair<Long, Long> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // Round 1 Area A: only the active user's cache is readable —
        // after sign-out or an account switch the previous user's
        // counts must not render, even before the async refresh lands.
        val cachedUserId = boundedUidOrNull(
            identityPrefs(context)
                .safeGetString(KEY_CACHED_USER_ID, null)
        )
        // P3-7: blank active uid falls back to the
        // cached owner (unless signed out) instead of
        // blanking the widget; a present active uid
        // still must match the cached owner exactly.
        val activeUserId = getStoredActiveUserId(context)
            ?: cachedUserId?.takeIf { !isSignedOut(context) }
        if (activeUserId == null || cachedUserId != activeUserId) {
            return 0L to 0L
        }
        // Round 3 Area A P2-7: cached counts render only for the
        // signed-in Firebase user.
        val identity = firebaseIdentity()
        if (identity.authAvailable && identity.uid != activeUserId) {
            return 0L to 0L
        }
        val storedDate = prefs.safeGetString(KEY_CACHED_DATE_KEY, null)
        val today = if (storedDate == todayKey) {
            com.example.boundedDisplayCount(
                prefs.safeGetLong(KEY_CACHED_TODAY_COUNT, 0L)
            )
        } else {
            0L
        }
        // Round 44 Area A F6: a corrupt cached
        // total clamps on read too.
        val total = com.example.boundedDisplayTotal(
            prefs.safeGetLong(KEY_CACHED_TOTAL_COUNT, 0L)
        )
        return today to total
    }

    suspend fun resolveUserId(
        context: Context,
        db: AppDatabase = AppDatabase.getInstance(context),
        userIdOverride: String? = null
    ): String {
        val signedOut = isSignedOut(context)
        val identity = firebaseIdentity()
        val verified = verifiedUserId(
            override = userIdOverride,
            stored = getStoredActiveUserId(context),
            identity = identity,
            signedOut = signedOut
        )
        if (verified != FALLBACK_USER_ID) {
            if (getStoredActiveUserId(context) != verified) {
                setActiveUserId(context, verified)
            }
            return verified
        }
        // Auth available but signed out / override mismatch: refuse.
        // The DB-latest fallback must not resurrect a signed-out user
        // (Round 1) or override Firebase identity (Round 3 P2-7).
        if (identity.authAvailable || signedOut ||
            boundedUidOrNull(userIdOverride) != null ||
            (userIdOverride != null &&
                userIdOverride.length > 128)
        ) {
            return FALLBACK_USER_ID
        }
        // Auth not initialized yet (early boot): DB fallback as before.
        val latestFromDb = boundedUidOrNull(
            runCatching {
                db.userProfileDao().getLatestUserId()
            }.getOrNull()
        )
        if (latestFromDb != null) {
            setActiveUserId(context, latestFromDb)
            return latestFromDb
        }
        return FALLBACK_USER_ID
    }

    /** Synchronous check for a real signed-in user (no DB read). */
    fun hasRealUserId(context: Context): Boolean {
        val appContext = context.applicationContext
        // Round 6 Area A P1: no pill start during deletion.
        if (isDeletionInProgress(appContext)) return false
        // Round 11 Area A P2-4: the explicit signed-out marker
        // wins even while Firebase still reports the uid (the
        // sign-out credential-clear window) — the pill could
        // restart under the account being signed out.
        if (isSignedOut(appContext)) return false
        val identity = firebaseIdentity()
        if (identity.authAvailable) return identity.uid != null
        return getStoredActiveUserId(appContext) != null
    }

    /**
     * Round 43 Area A F3: belt-and-braces around the
     * widget count reads. The SQL total is per-row
     * clamped now, but this path had NO catch at all
     * — a database failure (the old SUM overflow)
     * crashed widget refresh/tap. Null on failure:
     * callers fall back to the cached counts and
     * never cache a fabricated 0/0 over them.
     * Today is display-clamped; the total arrives
     * clamped per row from SQL.
     */
    private suspend fun readCountsOrNull(
        db: AppDatabase,
        userId: String,
        todayKey: String
    ): Pair<Long, Long>? = try {
        val dailyDao = db.dailyCountDao()
        val todayCount = com.example.boundedDisplayCount(
            dailyDao.getDay(userId, todayKey)?.count ?: 0L
        )
        // Round 44 Area A F6: sane total bound.
        val totalCount = com.example.boundedDisplayTotal(
            dailyDao.getTotalCountOnce(userId)
        )
        todayCount to totalCount
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    suspend fun readCountsFromDatabase(
        context: Context,
        db: AppDatabase = AppDatabase.getInstance(context),
        userIdOverride: String? = null,
        todayKey: String = LocalDate.now().toString()
    ): WidgetCountsSnapshot {
        val userId = resolveUserId(context, db, userIdOverride)
        val counts = readCountsOrNull(db, userId, todayKey)
        if (counts == null) {
            val (cachedToday, cachedTotal) =
                getCachedCounts(context, todayKey)
            return WidgetCountsSnapshot(
                userId = userId,
                todayCount = cachedToday,
                totalCount = cachedTotal
            )
        }
        val (todayCount, totalCount) = counts
        cacheLatestCounts(context, todayCount, totalCount, todayKey, userId = userId)
        return WidgetCountsSnapshot(
            userId = userId,
            todayCount = todayCount,
            totalCount = totalCount
        )
    }

    suspend fun incrementCountAndSync(
        context: Context,
        delta: Long = 1L,
        db: AppDatabase = AppDatabase.getInstance(context),
        userIdOverride: String? = null,
        todayKey: String = LocalDate.now().toString(),
        nowMillis: Long = System.currentTimeMillis()
    ): WidgetCountsSnapshot {
        val appContext = context.applicationContext
        // Round 6 Area A P1: widget/floating taps refuse while an
        // account deletion runs — checked before AND after the
        // identity resolve, so a guard landing mid-resolve still
        // blocks the write.
        if (isDeletionInProgress(appContext)) {
            return WidgetCountsSnapshot(
                userId = FALLBACK_USER_ID, todayCount = 0L,
                totalCount = 0L, accepted = false
            )
        }
        val userId = resolveUserId(appContext, db, userIdOverride)
        if (isDeletionInProgress(appContext, userId)) {
            return WidgetCountsSnapshot(
                userId = userId, todayCount = 0L,
                totalCount = 0L, accepted = false
            )
        }
        // R3-P2-27: never count under the fallback id — those taps were
        // orphaned on sign-in. Refuse the write (and the sync queue) and
        // return an empty snapshot; the user must sign in first.
        if (userId == FALLBACK_USER_ID) {
            return WidgetCountsSnapshot(
                userId = userId, todayCount = 0L, totalCount = 0L, accepted = false
            )
        }
        val dailyDao = db.dailyCountDao()
        // Round 28 Area A F10: hoisted out of the delta
        // block — tapEpoch was declared inside it but read
        // below it (unresolved), and the actually-added
        // amount is needed after the write to tell a cap
        // zero-move from a counted tap.
        var tapEpoch = -1L
        var addedAmount = 0L
        // Round 44 Area A F3: zero-added heal wrote
        // pending — it must still enqueue sync.
        var healWrotePending = false
        if (delta > 0L) {
            // Round 7 Area A P2: check+write under the deletion
            // write mutex — beginAccountDeletion waits for this
            // section, so the guard cannot land between the
            // check and the Room write (the tap then either
            // lands before the guard and is wiped with the
            // account, or sees the guard and refuses).
            // Round 17 Area A P3-2: epoch captured inside the
            // write mutex, bound to the post-write record.
            val accepted = deletionWriteMutex.withLock {
                // Round 16 Area A P2-2: re-verify identity
                // INSIDE the mutex (see
                // widgetTapIdentityStillValid) — resolve
                // happened before queueing, and a sign-out /
                // account switch in between must not let
                // this tap write under the old uid.
                if (isDeletionInProgress(appContext, userId) ||
                    !widgetTapIdentityStillValid(
                        userId = userId,
                        identity = firebaseIdentity(),
                        signedOut = isSignedOut(appContext),
                        storedActiveUserId =
                            getStoredActiveUserId(appContext)
                    )
                ) {
                    false
                } else {
                    // Round 1 Area A: stamp the day with the target in force,
                    // like DuroodRepository.incrementCount — pill/widget taps
                    // created the day with target 0, so History judged it by
                    // whatever target was set later (R4-C9).
                    val target = runCatching { db.userProfileDao().getProfile(userId)?.dailyTarget }
                        .getOrNull()?.takeIf { it > 0 }
                        ?: com.example.data.DuroodRepository.DEFAULT_DAILY_TARGET
                    val result = dailyDao.incrementDayResult(
                        userId = userId,
                        dateKey = todayKey,
                        delta = delta,
                        nowMillis = nowMillis,
                        target = target
                    )
                    addedAmount = result.added
                    healWrotePending = result.wrotePending
                    tapEpoch = unsyncedTapSnapshot(appContext).epoch
                    true
                }
            }
            if (!accepted) {
                return WidgetCountsSnapshot(
                    userId = userId, todayCount = 0L,
                    totalCount = 0L, accepted = false
                )
            }
        }
        // Round 43 Area A F3: a failed post-tap read
        // must not crash the tap or cache 0/0 — fall
        // back to the cached counts for the snapshot
        // and skip the cache/widget push; the tap
        // itself already landed and still syncs.
        val readCounts = readCountsOrNull(db, userId, todayKey)
        val (todayCount, totalCount) = readCounts
            ?: getCachedCounts(appContext, todayKey)
        if (readCounts != null) {
            cacheLatestCounts(appContext, todayCount, totalCount, todayKey, userId = userId)
            OneCroreWidgetProvider.updateAllWidgetsWithCounts(appContext, todayCount, totalCount, userId = userId)
        }
        // Round 32 Area A F3: a floating-pill / widget
        // tap that completes today's target retracts a
        // posted reminder even when the VM (and its
        // count hook) is dead.
        com.example.notifications.ReminderScheduler
            .cancelPostedRemindersIfTargetComplete(
                appContext, userId, db, todayKey
            )

        // Round 28 Area A F10: at the 100M cap the tap
        // counted nothing. Report it refused — no
        // session bump, flash or vibration — and do
        // not record an unsynced tap for it. The
        // widget above still shows the true counts.
        // Round 44 Area A F3: a LEGIT zero-move wrote
        // nothing and enqueues no sync; a zero-added
        // corrupt-row heal DID write pendingSync, so
        // it enqueues sync before returning refused
        // (the old comment claimed the DAO wrote
        // nothing in both cases — false for a heal).
        if (delta > 0L && addedAmount <= 0L) {
            if (healWrotePending) {
                SyncWorker.enqueueWhenOnline(appContext)
            }
            return WidgetCountsSnapshot(
                userId = userId,
                todayCount = todayCount,
                totalCount = totalCount,
                accepted = false
            )
        }

        // Queue background WorkManager outbox sync (NO cloud write per single tap)
        SyncWorker.enqueueWhenOnline(appContext)

        // P3-9: atomic RMW (see recordUnsyncedTap).
        // Round 17 Area A P3-2: bound to this tap's
        // uid+epoch (see recordUnsyncedTapForUser); the
        // threshold sync it may trigger re-checks the uid
        // before syncing, so a switch in between never
        // syncs the new account on the old tap's behalf.
        if (delta > 0L && recordUnsyncedTapForUser(
                appContext, userId, tapEpoch
            )
        ) {
            if (NetworkMonitor.isCurrentlyOnline(appContext)) {
                bridgeScope.launch {
                    try {
                        if (!isDeletionInProgress(appContext, userId) &&
                            !isSignedOut(appContext) &&
                            getStoredActiveUserId(appContext) == userId
                        ) {
                            com.example.data.DuroodRepository(appContext)
                                .syncWithCloud(expectedUserId = userId)
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Background sync failure retries via SyncWorker.
                    }
                }
            }
        }

        return WidgetCountsSnapshot(
            userId = userId,
            todayCount = todayCount,
            totalCount = totalCount
        )
    }

    fun refreshWidgetsFromDatabaseAsync(
        context: Context,
        todayCountHint: Long? = null,
        totalCountHint: Long? = null,
        // Round 2 Area A P2-6: hint counts are keyed to their owner;
        // without an owner they are attributed to the active user
        // only at call time (legacy callers), never across a switch.
        userId: String? = null
    ) {
        val appContext = context.applicationContext
        if (todayCountHint != null && totalCountHint != null) {
            cacheLatestCounts(appContext, todayCountHint, totalCountHint, userId = userId)
            OneCroreWidgetProvider.updateAllWidgetsWithCounts(
                appContext, todayCountHint, totalCountHint, userId = userId
            )
            return
        }
        bridgeScope.launch {
            // Round 43 Area A F3: refresh never crashes
            // the process on a database failure.
            try {
                val snap = readCountsFromDatabase(appContext)
                OneCroreWidgetProvider.updateAllWidgetsWithCounts(
                    context = appContext,
                    todayCount = snap.todayCount,
                    totalCount = snap.totalCount,
                    userId = snap.userId
                )
            } catch (
                e: kotlinx.coroutines.CancellationException
            ) {
                throw e
            } catch (_: Exception) {
                // Cached counts stay on the widget.
            }
        }
    }

    fun resetForTest(context: Context) {
        synchronized(deletionGuardLock) {
            pendingDeletionUserId = null
            identityMigrationDurable = null
            identityWriteDurable = null
            unsyncedMigrationDurable = null
            countsScrubDurable = null
            deletionGuardClearPendingUid = null
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .clear()
                .commit()
            context.applicationContext
                .getSharedPreferences(
                    IDENTITY_PREFS_NAME, Context.MODE_PRIVATE
                )
                .edit()
                .clear()
                .commit()
        }
    }
}
