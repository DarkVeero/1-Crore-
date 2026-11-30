package com.example.announcements

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.sync.SyncWorker
import com.example.widget.WidgetAndFloatingBridge
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class AnnouncementMessagingService : FirebaseMessagingService() {

    // S-P3-2: the handler runs on an IO coroutine, not on the FCM thread.
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        AnnouncementNotificationHelper.resubscribeToAnnouncementsTopic(applicationContext)
    }

    // Fix 119 (Round 7 A-P2-2): cancel the posted tray notification for
    // a paused/deleted announcement. Same id formula as the post path
    // (AnnouncementNotificationHelper: hashCode + 4000).
    private fun cancelTrayNotification(context: android.content.Context, announcementId: String) {
        runCatching {
            val nm = context.applicationContext
                .getSystemService(android.content.Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            nm.cancel(announcementId.hashCode() + 4000)
        }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)
        // Fix R5-S-P2-1 (Round 5): never process pushes with no signed-in
        // user. After sign-out / account deletion a queued or re-delivered
        // push must not post a notification, record history, or re-store
        // the old UID as active (resolveUserId falls back to the latest
        // Room UID and stores it). The unsubscribe in signOutUser stops
        // delivery; this guard covers the pushes that slip through.
        if (Firebase.auth.currentUser == null) return
        // Fix 158 (Round 10 L3-P2-2): the announcement poller piggybacks
        // a sync trigger on every topic send (data sync=true). A data
        // message wakes the app even when it is closed, so pending offline
        // counts flush through SyncWorker without waiting for the next
        // open or the 15-min WorkManager slot (which OEM kills can
        // suppress on Tecno-class phones). Runs BEFORE the type branches
        // below, so delete/pause pushes trigger a sync too, and it never
        // interferes with the announcement handling itself.
        // Fallback, unchanged: opening the app syncs (triggerSync on
        // resume + the 5-minute loop), and the 15-min periodic SyncWorker
        // covers phones that got no announcement push at all.
        if (message.data["sync"] == "true") {
            SyncWorker.enqueueWhenOnline(applicationContext)
        }
        // Fix 71: a delete push carries no notification — it tells this phone
        // to drop the owner's deleted announcement at once, even with the app
        // closed. Handle it before the announcement parse (a tombstoned doc
        // parses to nothing, so the parse path would just drop it silently).
        if (message.data["type"] == "announcement_deleted") {
            val deletedId = (message.data["announcementId"] ?: message.data["id"])
                ?.trim().orEmpty()
            if (deletedId.isNotBlank()) {
                serviceScope.launch {
                    // Fix 119 (Round 7 A-P2-2): the tray notification stays
                    // tappable otherwise — and tapping it would resurrect
                    // the deleted announcement. Same id formula as the
                    // post path (AnnouncementNotificationHelper).
                    cancelTrayNotification(applicationContext, deletedId)
                    runCatching {
                        val userId = WidgetAndFloatingBridge.resolveUserId(applicationContext)
                        AnnouncementHistoryStore.removeAnnouncementById(
                            context = applicationContext,
                            userId = userId,
                            announcementId = deletedId
                        )
                    }
                    AnnouncementScheduledDispatcher.cancelScheduledAnnouncement(
                        applicationContext, deletedId
                    )
                }
            }
            return
        }
        // Fix 118 (Round 6 S6-P3-2): a pause retract — the owner paused an
        // announcement that was already pushed. Cancel the scheduled copy
        // and dismiss an on-screen popup, but keep the history entry (the
        // doc still exists; it reappears on unpause).
        if (message.data["type"] == "announcement_paused") {
            val pausedId = (message.data["announcementId"] ?: message.data["id"])
                ?.trim().orEmpty()
            if (pausedId.isNotBlank()) {
                serviceScope.launch {
                    // Fix 119 (Round 7 A-P2-2): cancel the posted tray
                    // notification too — otherwise tapping it resurrects
                    // the paused announcement.
                    cancelTrayNotification(applicationContext, pausedId)
                    AnnouncementScheduledDispatcher.cancelScheduledAnnouncement(
                        applicationContext, pausedId
                    )
                    // Fix 135 (Round 9 A1): do NOT call
                    // AnnouncementScheduleStore.removeAnnouncement again
                    // here — cancelScheduledAnnouncement already removed
                    // the stored copy, and a second remove finds no copy,
                    // falls to the version-0 branch, and CLEARS the
                    // dispatched flag Fix 128 just re-marked — so a
                    // redelivered pre-pause push re-posted the paused
                    // announcement. One removal is the whole fix.
                    AnnouncementHistoryStore.emitPausedAnnouncementId(pausedId)
                }
            }
            return
        }
        val parsedItem = AnnouncementParser.parseFromFcmData(
            messageId = message.messageId,
            notificationTitle = message.notification?.title,
            notificationBody = message.notification?.body,
            data = message.data
        ) ?: return

        // Fix 165 (Round 10 L4-P2-1): persist the receipt synchronously,
        // BEFORE the coroutine below — the handler runs on an IO
        // coroutine with no goAsync() (unavailable on
        // FirebaseMessagingService in this build), so a process death
        // between here and the handler's own save loses the receipt
        // entirely. The store copy is what the retry worker (below) and
        // the next app-start reschedule re-evaluate; the handler still
        // re-checks eligibility before posting, so an ineligible item
        // never posts spuriously. A pending local edit is never
        // overwritten (preservePendingLocalEdit). Expired items are
        // dropped by the store itself; future items are armed by the
        // handler's scheduleOrDispatch path as before.
        runCatching {
            AnnouncementScheduleStore.saveAnnouncement(
                applicationContext, parsedItem, preservePendingLocalEdit = true
            )
        }
        // Fix 165 (Round 10 L4-P2-1): WorkManager retry for the receipt —
        // if the process dies mid-handling, this one-time worker fires
        // after the 10-min gap and re-dispatches any still-due saved
        // item. KEEP dedupes repeat receipts; a handled receipt is a
        // no-op for the worker (dispatched flag set, nothing due).
        AnnouncementFcmRetryWorker.enqueue(applicationContext)

        // S-P3-2: the old runBlocking held the FCM messaging thread until
        // the whole handler finished (DB reads + caps + notification), and
        // Firebase kills the service if onMessageReceived takes too long.
        // Hand the work to an IO coroutine and return at once. NOTE: goAsync()
        // is NOT available on FirebaseMessagingService in this build (CI:
        // "Unresolved reference 'goAsync'"), so there is no pending-result
        // keeping the service alive — the work is fast (three small DB
        // aggregates + notification), and the 5-minute pending-announcement
        // retry (fix 25) covers the rare case of the process dying mid-work.
        serviceScope.launch {
            AnnouncementNotificationHelper.handleIncomingFcmAnnouncement(
                context = applicationContext,
                item = parsedItem
            )
        }
    }
}

// Fix 165 (Round 10 L4-P2-1): WorkManager retry for unprocessed FCM
// announcement receipts. Enqueued by AnnouncementMessagingService on
// every announcement receipt; fires once, 10 minutes later (past the
// 10-min show gap), and re-dispatches any saved item that is still due
// and eligible. If the process died mid-handling, the receipt survives
// in the schedule store (saved synchronously by the service) and this
// worker is what recovers it — the FCM coroutine alone had no such
// guarantee (no goAsync() on FirebaseMessagingService in this build).
// A handled receipt is a no-op (dispatched flag set, nothing due); a
// still-capped receipt stays saved for the next app-start reschedule.
// Kept in this file (same package, no new file) — it is only ever
// enqueued from the FCM service.
class AnnouncementFcmRetryWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        return runCatching {
            AnnouncementScheduledDispatcher.dispatchDueAnnouncements(applicationContext)
            Result.success()
        }.getOrDefault(Result.retry())
    }

    companion object {
        private const val UNIQUE_FCM_RETRY_WORK = "one_crore_fcm_announcement_retry"

        fun enqueue(context: Context) {
            val appContext = context.applicationContext
            val request = OneTimeWorkRequestBuilder<AnnouncementFcmRetryWorker>()
                .setInitialDelay(10, TimeUnit.MINUTES)
                .build()
            try {
                WorkManager.getInstance(appContext)
                    .enqueueUniqueWork(
                        UNIQUE_FCM_RETRY_WORK,
                        ExistingWorkPolicy.KEEP,
                        request
                    )
            } catch (_: IllegalStateException) {
                // Ignored in test environments where WorkManager is intentionally uninitialized
            }
        }
    }
}
