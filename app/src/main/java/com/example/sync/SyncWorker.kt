package com.example.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.data.DuroodRepository
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestoreException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class SyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val currentUser = Firebase.auth.currentUser ?: return Result.success()
        // Round 6 Area A P1: background sync/group flush refuse
        // during account deletion (retry: by then the user is
        // signed out and this returns success above).
        if (com.example.widget.WidgetAndFloatingBridge
                .isDeletionInProgress(applicationContext, currentUser.uid)
        ) {
            return Result.retry()
        }
        val repository = DuroodRepository(applicationContext)

        // Fix 322 Step 1 (9 Dec 2026, full A–Z audit): the 15-min
        // periodic worker ran a FULL sync (profile + every daily_counts
        // doc + every custom counter) even when nothing was pending —
        // ~300 reads per run × 96 runs/day ≈ 29k reads/day for one
        // user, most of the 50k quota. Gate on pending work, exactly
        // like the 5-min foreground loop: personal pending
        // (daily/profile/custom) or dirty groups. Pulls still happen
        // on app open (init sync) and foreground triggers.
        // P2-7: pending group OPS (leave/remove/rename/target/owner/
        // join/create/delete) count as pending work too — the old
        // gate only saw dirty stats, so an offline leave/rename never
        // retried in the background, only on the next hub open.
        // Round 3 Area B P3-13: current-user pending only — another
        // account's pending group ops on this phone must not wake
        // this user's worker into a full refresh.
        // Round 13 Area A P3-6: this read sat OUTSIDE every
        // guard — a throw (corrupted pending-ops prefs) escaped
        // doWork as a worker failure and killed the periodic
        // series. Wrap and classify like the sync halves:
        // transient -> retry, non-retryable -> success.
        val pendingGroupOpsResult = runCatchingCancellable {
            com.example.groups.GroupRepository.hasPendingGroupOps(
                applicationContext, currentUser.uid
            )
        }
        val pendingGroupOpsError = pendingGroupOpsResult.exceptionOrNull()
        if (pendingGroupOpsError != null) {
            return if (shouldRetrySyncWork(
                    syncError = pendingGroupOpsError,
                    groupError = null,
                    isNonRetryable = { isNonRetryableFailure(it) },
                    isAlreadyInProgress = { isAlreadyInProgressSync(it) }
                )
            ) {
                Result.retry()
            } else {
                Result.success()
            }
        }
        val hasPendingGroupOps =
            pendingGroupOpsResult.getOrDefault(false)
        // Round 12 Area A P3-8: runCatching swallowed
        // CancellationException — a cancelled worker ran the
        // group half anyway and reported retry/success
        // instead of stopping. Every half rethrows CE.
        // Round 14 Area A P3-5: a pending-check DB failure
        // was getOrDefault(false) — with no group ops the
        // worker reported SUCCESS and the pending rows
        // waited for the next periodic run (or forever, if
        // the DB kept failing at this exact read). Classify
        // it like the group-ops read above: transient ->
        // retry. When group ops ARE pending the run
        // proceeds (the group half can still land) and the
        // error rides into the final classification below.
        val pendingWorkResult = runCatchingCancellable {
            repository.observeHasPendingSync(currentUser.uid).first()
        }
        val pendingWorkError = pendingWorkResult.exceptionOrNull()
        if (pendingWorkError != null && !hasPendingGroupOps) {
            return if (shouldRetrySyncWork(
                    syncError = pendingWorkError,
                    groupError = null,
                    isNonRetryable = { isNonRetryableFailure(it) },
                    isAlreadyInProgress = { isAlreadyInProgressSync(it) }
                )
            ) {
                Result.retry()
            } else {
                Result.success()
            }
        }
        val hasPendingWork =
            pendingWorkResult.getOrDefault(false) || hasPendingGroupOps
        if (!hasPendingWork) return Result.success()

        // Round 17 Area A P3-1: re-check identity right
        // before the personal half, like the group half
        // below — the pending/deletion checks above were
        // for currentUser, and a sign-out/switch/deletion
        // landing during them must not sync whoever is
        // signed in now. The repository call is uid-bound
        // too, closing the window after this check.
        if (!shouldRunGroupFlushAfterSync(
                currentUid = runCatching {
                    Firebase.auth.currentUser?.uid
                }.getOrNull(),
                expectedUid = currentUser.uid,
                signedOut = com.example.widget.WidgetAndFloatingBridge
                    .isSignedOut(applicationContext),
                deletionInProgress =
                    com.example.widget.WidgetAndFloatingBridge
                        .isDeletionInProgress(
                            applicationContext, currentUser.uid
                        )
            )
        ) {
            return if (com.example.widget.WidgetAndFloatingBridge
                    .isDeletionInProgress(
                        applicationContext, currentUser.uid
                    )
            ) {
                Result.retry()
            } else {
                Result.success()
            }
        }
        val syncResult: kotlin.Result<Unit> = runCatchingCancellable {
            // Fix 115 (Round 6 S6-P3-3): no outer timeout here — syncWithCloud
            // already bounds itself with the same 10s timeout, and the outer
            // wrapper always fired first, so the inner timeout path never ran.
            repository.syncWithCloud(
                expectedUserId = currentUser.uid
            ).getOrThrow()
        }

        // P3-8: re-check sign-out between the halves — the
        // personal sync can take seconds, and flushing groups
        // under an account that just signed out (or switched,
        // or started deleting) writes under the wrong uid.
        if (!shouldRunGroupFlushAfterSync(
                currentUid = runCatching {
                    Firebase.auth.currentUser?.uid
                }.getOrNull(),
                expectedUid = currentUser.uid,
                signedOut = com.example.widget.WidgetAndFloatingBridge
                    .isSignedOut(applicationContext),
                deletionInProgress =
                    com.example.widget.WidgetAndFloatingBridge
                        .isDeletionInProgress(
                            applicationContext, currentUser.uid
                        )
            )
        ) {
            return if (com.example.widget.WidgetAndFloatingBridge
                    .isDeletionInProgress(
                        applicationContext, currentUser.uid
                    )
            ) {
                Result.retry()
            } else {
                // Signed out / switched: the next periodic run
                // evaluates whoever is signed in then.
                Result.success()
            }
        }

        // Round 32 Area A F3: a pull that completes
        // today's target (counted on another device)
        // retracts a posted reminder — the VM hook
        // does not run while the app is dead. Judged
        // from Room after the sync half, success or
        // partial failure alike.
        // Round 33 Area A F9: judged AFTER the
        // sign-out/switch recheck above — it used to
        // run before it, so a switch during the sync
        // retracted the NEW user's reminder based on
        // the old uid's completion.
        runCatchingCancellable {
            com.example.notifications.ReminderScheduler
                .cancelPostedRemindersIfTargetComplete(
                    applicationContext, currentUser.uid
                )
        }

        // Round 14 Area B P3-8: capture the group half's
        // Boolean outcome. refreshGroupsFromServer returns
        // false for a cache-only/failed/malformed read with
        // NO exception — discarding it ended the worker as
        // success and the pending ops waited for the next
        // periodic run (or a hub open). Flush-only path:
        // dirty groups still owed after the flush retry too.
        val groupFlushResult: kotlin.Result<Boolean> =
            runCatchingCancellable {
                // Fix 115 (Round 6 S6-P3-3): same — the flush owns its own
                // errors (best-effort, returns Boolean); no outer timeout.
                // P2-7: refreshGroupsFromServer retries every pending
                // group op and flushes dirty stats first; run it when ops
                // are pending, plain flush otherwise (quota).
                if (hasPendingGroupOps) {
                    com.example.groups.GroupRepository
                        .refreshGroupsFromServer(
                            applicationContext, currentUser.uid
                        )
                } else {
                    com.example.groups.GroupRepository
                        .flushDirtyGroupsToCloud(
                            applicationContext, currentUser.uid
                        )
                    com.example.groups.GroupRepository
                        .getDirtyGroupSyncIds(
                            applicationContext, currentUser.uid
                        ).isEmpty()
                }
            }

        val syncError = syncResult.exceptionOrNull()
        val groupError = groupFlushResult.exceptionOrNull()

        // Round 10 Area A P3-1: Result.failure() killed the
        // periodic series, so non-retryable errors end the run
        // as success (the 15-min cadence is the retry).
        // Round 11 Area A P3-4: that only holds when EVERY
        // failure is non-retryable (or the benign
        // already-in-progress sync). A mixed run — e.g.
        // personal sync PERMISSION_DENIED while the group
        // flush hit a transient UNAVAILABLE — used to end as
        // success and lose the group retry entirely. Any
        // transient part retries; Result.retry() keeps the
        // periodic series alive.
        // Account switched during the group half: its false
        // outcome belongs to the previous account — do not
        // retry under the new one (periodic re-evaluates).
        // Deletion in progress still retries (see above).
        val groupHalfRetry = shouldRetryGroupHalf(
            groupSucceeded = groupFlushResult.getOrNull()
        ) && (
            Firebase.auth.currentUser?.uid == currentUser.uid ||
                com.example.widget.WidgetAndFloatingBridge
                    .isDeletionInProgress(
                        applicationContext, currentUser.uid
                    )
            )
        return if (groupHalfRetry || shouldRetrySyncWork(
                syncError = syncError,
                groupError = groupError,
                pendingError = pendingWorkError,
                isNonRetryable = { isNonRetryableFailure(it) },
                isAlreadyInProgress = { isAlreadyInProgressSync(it) }
            )
        ) {
            Result.retry()
        } else {
            Result.success()
        }
    }

    private fun isNonRetryableFailure(throwable: Throwable?): Boolean {
        if (throwable == null) return false
        val causes = generateSequence(throwable) { it.cause }
        for (cause in causes) {
            if (isNonRetryableSyncFailure(
                    firestoreCode = (cause as? FirebaseFirestoreException)?.code,
                    isAuthException = cause is FirebaseAuthException,
                    message = cause.message
                )
            ) {
                return true
            }
        }
        return false
    }

    // A-NEW-4 (Round 11): walks the cause chain like
    // isPermanentFailure, but matches only the tryLock
    // "already in progress" TimeoutException (DuroodRepository.kt) —
    // deliberately NOT any TimeoutException, so a genuine sync timeout
    // still retries.
    private fun isAlreadyInProgressSync(throwable: Throwable): Boolean {
        var cause: Throwable? = throwable
        while (cause != null) {
            if (cause is TimeoutException &&
                cause.message?.contains("Sync already in progress") == true
            ) {
                return true
            }
            cause = cause.cause
        }
        return false
    }

    companion object {
        /** runCatching that never swallows cancellation. */
        internal suspend fun <T> runCatchingCancellable(
            block: suspend () -> T
        ): kotlin.Result<T> = try {
            kotlin.Result.success(block())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            kotlin.Result.failure(e)
        }

        /**
         * Round 14 Area B P3-8: the group half reported
         * not-landed (refresh false / dirty still owed) with
         * no exception — retry. Null = it threw; the error
         * classification decides. Deliberately NOT "pending
         * ops still exist": denied-op backoff (1h) and
         * future-only mirrors would retry-loop quota.
         */
        internal fun shouldRetryGroupHalf(
            groupSucceeded: Boolean?
        ): Boolean = groupSucceeded == false

        /** P3-8: group half runs only for the same signed-in
         *  account, not signed out, not deleting. */
        internal fun shouldRunGroupFlushAfterSync(
            currentUid: String?,
            expectedUid: String,
            signedOut: Boolean,
            deletionInProgress: Boolean
        ): Boolean = currentUid == expectedUid &&
            !signedOut && !deletionInProgress

        /**
         * Round 11 Area A P3-4: retry iff at least one part
         * failed transiently. Non-retryable failures and the
         * benign "sync already in progress" never retry on
         * their own, and never mask a transient sibling.
         */
        internal fun shouldRetrySyncWork(
            syncError: Throwable?,
            groupError: Throwable?,
            isNonRetryable: (Throwable) -> Boolean,
            isAlreadyInProgress: (Throwable) -> Boolean,
            // Round 14 Area A P3-5: the pending-check DB
            // failure, when the run proceeded for group ops.
            pendingError: Throwable? = null
        ): Boolean = listOfNotNull(
            syncError, groupError, pendingError
        ).any { error ->
            !isNonRetryable(error) && !isAlreadyInProgress(error)
        }

        /**
         * Round 10 Area A P3-1: failures a backoff retry cannot
         * heal — permission/auth denials and the deleted-account
         * refusal. The worker ends the run as success for these
         * (see doWork) so the periodic series survives.
         * Fix 120 (Round 7 S-P3-1): the deleted-account failure is
         * an IllegalStateException, not a Firestore/Auth
         * exception — without this the worker retried a dead
         * account forever, every 15 minutes.
         */
        internal fun isNonRetryableSyncFailure(
            firestoreCode: FirebaseFirestoreException.Code?,
            isAuthException: Boolean,
            message: String?
        ): Boolean =
            firestoreCode == FirebaseFirestoreException.Code.RESOURCE_EXHAUSTED ||
                firestoreCode == FirebaseFirestoreException.Code.PERMISSION_DENIED ||
                firestoreCode == FirebaseFirestoreException.Code.UNAUTHENTICATED ||
                isAuthException ||
                message?.contains(
                    DuroodRepository.ACCOUNT_DELETED_ON_ANOTHER_DEVICE_MESSAGE
                ) == true ||
                // Round 17 Area A P3-1: bound sync refused a
                // switched account — retrying this run would
                // re-refuse; the next periodic run evaluates
                // whoever is signed in then.
                message?.contains(
                    DuroodRepository.SYNC_ACCOUNT_CHANGED_MESSAGE
                ) == true

        private const val UNIQUE_SYNC_WORK = "one_crore_background_sync"
        private const val UNIQUE_PERIODIC_SYNC_WORK = "one_crore_periodic_sync"

        // Fix 122 (Round 7 U-P3-1): enqueueWhenOnline used to run
        // WorkManager's enqueue (disk I/O) on the CALLER's thread — every
        // counter tap, on the main thread. All 18 call sites are fixed at
        // once by dispatching here: the enqueue now runs on a shared IO
        // scope, and the callers return immediately.
        private val enqueueScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        fun enqueueWhenOnline(context: Context) {
            enqueueScope.launch {
            val appContext = context.applicationContext
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            // Fix 157: debounce. Har tap enqueue karta tha, worker khatam
            // hote hi agla tap naya FULL sync (poori history SERVER reads)
            // chala deta tha — shared 50k/day quota isi se khatam hota tha,
            // phir group create/join/sync sab RESOURCE_EXHAUSTED. 90s delay
            // se taps ek sync mein jam jate hain; 100-tap batch, 5-min loop
            // aur manual sync foran wale raaste hain.
            val request = OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(constraints)
                .setInitialDelay(90, TimeUnit.SECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            try {
                // Fix 135 (Round 9 B7): KEEP, not REPLACE — this is called
                // on every tap, and REPLACE cancelled a RUNNING SyncWorker
                // each time, so a background sync was starved for as long
                // as the user kept tapping. A run that is already enqueued
                // or running covers the new tap (it reads pending rows when
                // it runs); rows that land after its read wait for the next
                // foreground trigger / 15-min periodic sync.
                WorkManager.getInstance(appContext)
                    .enqueueUniqueWork(UNIQUE_SYNC_WORK, ExistingWorkPolicy.KEEP, request)
            } catch (_: IllegalStateException) {
                // Ignored in test environments where WorkManager is intentionally uninitialized
            }
            }
        }

        // FIX: 15-minute periodic sync that also runs when the app is closed.
        // Call once at app start from OneCroreApp.onCreate().
        // Fix 156: UPDATE, not KEEP. Code 155 (first R8 build) renamed
        // this worker class, so periodic work scheduled by older builds
        // named a class that no longer existed and KEEP preserved that
        // dead schedule forever — background sync never ran. UPDATE
        // rewrites the stored request (class name included) on every
        // launch while preserving the period timing.
        fun enqueuePeriodicSync(context: Context) {
            val appContext = context.applicationContext
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val request = PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)
                .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            try {
                WorkManager.getInstance(appContext)
                    .enqueueUniquePeriodicWork(
                        UNIQUE_PERIODIC_SYNC_WORK,
                        ExistingPeriodicWorkPolicy.UPDATE,
                        request
                    )
            } catch (_: IllegalStateException) {
                // Ignored in test environments where WorkManager is intentionally uninitialized
            }
        }
    }
}
