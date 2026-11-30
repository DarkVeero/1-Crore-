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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class SyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val currentUser = Firebase.auth.currentUser ?: return Result.success()
        val repository = DuroodRepository(applicationContext)

        val syncResult: kotlin.Result<Unit> = runCatching {
            // Fix 115 (Round 6 S6-P3-3): no outer timeout here — syncWithCloud
            // already bounds itself with the same 10s timeout, and the outer
            // wrapper always fired first, so the inner timeout path never ran.
            repository.syncWithCloud().getOrThrow()
        }

        val groupFlushResult: kotlin.Result<Unit> = runCatching {
            // Fix 115 (Round 6 S6-P3-3): same — the flush owns its own
            // errors (best-effort, returns Boolean); no outer timeout.
            com.example.groups.GroupRepository.flushDirtyGroupsToCloud(applicationContext, currentUser.uid)
        }

        val syncError = syncResult.exceptionOrNull()
        val groupError = groupFlushResult.exceptionOrNull()

        if (isPermanentFailure(syncError) || isPermanentFailure(groupError)) {
            return Result.failure()
        }

        return if (syncResult.isSuccess && groupFlushResult.isSuccess) {
            Result.success()
        } else {
            Result.retry()
        }
    }

    private fun isPermanentFailure(throwable: Throwable?): Boolean {
        if (throwable == null) return false
        val causes = generateSequence(throwable) { it.cause }
        for (cause in causes) {
            if (cause is FirebaseFirestoreException) {
                if (cause.code == FirebaseFirestoreException.Code.PERMISSION_DENIED ||
                    cause.code == FirebaseFirestoreException.Code.UNAUTHENTICATED
                ) {
                    return true
                }
            }
            if (cause is FirebaseAuthException) {
                return true
            }
            // Fix 120 (Round 7 S-P3-1): the Fix 112 deleted-account failure
            // is an IllegalStateException, not a Firestore/Auth exception —
            // without this the worker retried a dead account forever, every
            // 15 minutes. The account is gone; no retry can ever succeed.
            if (cause is IllegalStateException &&
                cause.message?.contains(DuroodRepository.ACCOUNT_DELETED_ON_ANOTHER_DEVICE_MESSAGE) == true
            ) {
                return true
            }
        }
        return false
    }

    companion object {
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
            val request = OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(constraints)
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
        // Call once at app start from OneCroreApp.onCreate(); KEEP makes
        // repeat calls a no-op.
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
                        ExistingPeriodicWorkPolicy.KEEP,
                        request
                    )
            } catch (_: IllegalStateException) {
                // Ignored in test environments where WorkManager is intentionally uninitialized
            }
        }
    }
}
