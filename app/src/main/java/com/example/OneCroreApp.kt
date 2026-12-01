package com.example

import android.app.Application
import android.util.Log
import androidx.work.Configuration
import com.example.announcements.AnnouncementNotificationHelper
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
        // Fix 196 (diagnostic, temporary): watch Main for the post-sign-in
        // freeze and log its exact stack to logcat when it sticks.
        MainWatchdog.start()
        ReminderScheduler.ensureNotificationChannel(this)
        AnnouncementNotificationHelper.ensureNotificationChannel(this)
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
            runCatching {
                com.example.sync.SyncWorker.enqueuePeriodicSync(this@OneCroreApp)
            }.onFailure { Log.w(TAG, "Startup: periodic sync enqueue failed", it) }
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
                val repo = com.example.data.DuroodRepository(
                    localDb = com.example.data.local.AppDatabase.getInstance(this@OneCroreApp),
                    firestore = com.google.firebase.firestore.FirebaseFirestore.getInstance(),
                    auth = com.google.firebase.auth.FirebaseAuth.getInstance()
                )
                repo.retryPendingAnnouncementCloudWrites(this@OneCroreApp)
            }
            // Fix 192: warm the NAMED Firestore instance here (IO), not on
            // the main thread during the first sign-in. The ViewModel
            // factory calls getInstance(namedDb) while composing the first
            // home frame; if that first init is slow it blocks the frame.
            // Warming it at startup (while the user is on the sign-up
            // page) makes the factory's call return the cached instance.
            // Last in the block, so a hang here starves nothing above.
            runCatching {
                val namedDb = getString(com.example.R.string.firestore_database_id)
                com.google.firebase.firestore.FirebaseFirestore.getInstance(namedDb)
            }.onFailure { Log.w(TAG, "Startup: named Firestore warm-up failed", it) }
        }
    }

    companion object {
        private const val TAG = "OneCroreApp"
    }
}
