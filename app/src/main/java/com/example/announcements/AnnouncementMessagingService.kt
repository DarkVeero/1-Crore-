package com.example.announcements

import com.example.sync.SyncWorker
import com.example.widget.WidgetAndFloatingBridge
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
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
