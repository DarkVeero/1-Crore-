package com.example

import android.app.Application
import android.util.Log
import androidx.work.Configuration
import com.example.announcements.AnnouncementNotificationHelper
import com.example.notifications.GroupWeeklyTop3Worker
import com.example.notifications.ReminderScheduler
import com.example.update.UpdateCheckWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class OneCroreApp : Application(), Configuration.Provider {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().build()

    override fun onCreate() {
        super.onCreate()
        ReminderScheduler.ensureNotificationChannel(this)
        AnnouncementNotificationHelper.ensureNotificationChannel(this)
        GroupWeeklyTop3Worker.ensureNotificationChannel(this)
        // Fix R5-A-P3-7 (Round 5): the owner's saved daily announcement
        // cap used to load inside appScope.launch — an FCM push arriving
        // at a cold start could be decided before it loaded, so the
        // default cap 3 applied instead of the owner's setting. It is a
        // plain SharedPreferences read, so it loads synchronously here,
        // before any dispatch decision can run.
        runCatching {
            com.example.announcements.AnnouncementFrequencyStore.loadPersistedDailyCap(this)
        }.onFailure { Log.w(TAG, "Startup: daily cap load failed", it) }
        appScope.launch {
            // S-P2-7 (SM-D5): each startup step is guarded on its own. Before,
            // one failure in this sequential block killed every later step —
            // e.g. an FCM subscribe failure meant no update check, no periodic
            // sync, no reminders and no pending-announcement reschedule. A
            // failure is now logged and the rest still run. Order is unchanged.
            runCatching {
                AnnouncementNotificationHelper.ensureSubscribedToAnnouncementsTopic(this@OneCroreApp)
            }.onFailure { Log.w(TAG, "Startup: announcements topic subscribe failed", it) }
            runCatching {
                UpdateCheckWorker.scheduleDailyCheck(this@OneCroreApp)
            }.onFailure { Log.w(TAG, "Startup: daily update check schedule failed", it) }
            // Fix 303 (local search): start the staged download of the
            // search data files (starter first, then the full catalog)
            // and schedule the daily check for newer versions. Both are
            // idempotent and guarded — a failure here never blocks the
            // other startup steps, and the Durood counter works
            // regardless (search is the only thing that waits).
            runCatching {
                com.example.qa.LocalDataSync.ensureStarted(this@OneCroreApp)
            }.onFailure { Log.w(TAG, "Startup: local data sync start failed", it) }
            runCatching {
                com.example.qa.LocalDataSync.LocalDataSyncWorker.schedulePeriodicCheck(this@OneCroreApp)
            }.onFailure { Log.w(TAG, "Startup: periodic local data sync schedule failed", it) }
            runCatching {
                com.example.sync.SyncWorker.enqueuePeriodicSync(this@OneCroreApp)
            }.onFailure { Log.w(TAG, "Startup: periodic sync enqueue failed", it) }
            // Fix 323 Item E: weekly Top-3 local notification (6-hour
            // periodic worker, fires once per group for the most recently
            // finished ISO week).
            runCatching {
                GroupWeeklyTop3Worker.enqueuePeriodic(this@OneCroreApp)
            }.onFailure { Log.w(TAG, "Startup: weekly Top 3 enqueue failed", it) }
            runCatching {
                ReminderScheduler.rescheduleFromSavedStateIfPossible(this@OneCroreApp)
            }.onFailure { Log.w(TAG, "Startup: reminder reschedule failed", it) }
            runCatching {
                com.example.announcements.AnnouncementFrequencyStore.clearCachedAudienceContextsOnce(this@OneCroreApp)
            }.onFailure { Log.w(TAG, "Startup: audience cache migration failed", it) }
            runCatching {
                com.example.announcements.AnnouncementScheduledDispatcher.reschedulePendingAnnouncements(this@OneCroreApp)
            }.onFailure { Log.w(TAG, "Startup: pending-announcement reschedule failed", it) }
            runCatching {
                // Round 9 Area A (flagged): the secondary
                // constructor is the one wired to the NAMED
                // Firestore database + appContext. The old
                // primary-constructor call used the DEFAULT
                // Firestore instance (the app's data lives in
                // the named DB, so the startup retry wrote to
                // the wrong database) and a null appContext,
                // which made the repository's deletion guard
                // a no-op on this path.
                val repo = com.example.data.DuroodRepository(this@OneCroreApp)
                repo.retryPendingAnnouncementCloudWrites(this@OneCroreApp)
            }.onFailure { Log.w(TAG, "Startup: pending announcement retry failed", it) }
        }
    }

    companion object {
        private const val TAG = "OneCroreApp"
    }
}
