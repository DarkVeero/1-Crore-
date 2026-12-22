package com.example

import android.app.NotificationManager
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementAudience
import com.example.announcements.AnnouncementFrequencyStore
import com.example.announcements.AnnouncementHistoryStore
import com.example.announcements.AnnouncementItem
import com.example.announcements.AnnouncementNotificationHelper
import com.example.announcements.AnnouncementScheduleStore
import com.example.announcements.AnnouncementScheduledDispatcher
import com.example.data.DuroodRepository
import com.example.data.local.AppDatabase
import com.example.widget.WidgetAndFloatingBridge
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows

// Round 9 Area C regression tests.
// Structural (not directly testable here): the repository
// announcementWriteMutex serialization + mid-flight auth
// re-checks (FirebaseAuth cannot switch uid in Robolectric),
// the FCM delete/pause owner guard wiring in
// AnnouncementMessagingService (RemoteMessage receipt), the
// direct-tap owner check wiring in MainViewModel (the
// partition rule itself is tested below), and the FCM retry
// worker's Result.retry during deletion (WorkManager).
@RunWith(RobolectricTestRunner::class)
class AreaCRound9Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private val now = System.currentTimeMillis()
    private val day = 24L * 60L * 60L * 1000L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        if (FirebaseApp.getApps(context).isEmpty()) {
            FirebaseApp.initializeApp(context)
        }
        FirebaseAuth.getInstance().signOut()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        AnnouncementFrequencyStore.resetForTest(context)
        AnnouncementScheduleStore.resetForTest(context)
        AnnouncementHistoryStore.resetForTest(context)
        WidgetAndFloatingBridge.setActiveUserId(context, "u_a")
        // POST_NOTIFICATIONS is denied by default at
        // SDK 33+ in Robolectric; without the grant
        // canDeliverNotification() refuses every tray
        // post and the live controls below can never
        // post (Round 1/2 tests grant it the same way).
        Shadows.shadowOf(context as android.app.Application)
            .grantPermissions(
                android.Manifest.permission.POST_NOTIFICATIONS
            )
    }

    @After
    fun tearDown() {
        WidgetAndFloatingBridge.setActiveUserId(context, "u_a")
        db.close()
    }

    private fun item(
        id: String = "a1",
        version: Long = now - day,
        startAtMillis: Long = now - day,
        endAtMillis: Long = now + day,
        title: String = "T"
    ) = AnnouncementItem(
        id = id, title = title, body = "B",
        startAtMillis = startAtMillis, endAtMillis = endAtMillis,
        targetAudience = AnnouncementAudience.ALL,
        updatedAtMillis = version
    )

    private fun repo() = DuroodRepository(
        localDb = db,
        firestore = FirebaseFirestore.getInstance(),
        auth = FirebaseAuth.getInstance(),
        appContext = context
    )

    private fun trayNotifications() =
        Shadows.shadowOf(
            context.getSystemService(Context.NOTIFICATION_SERVICE)
                as NotificationManager
        ).allNotifications

    // P2-1: Home popup candidates are owner-partitioned — A's
    // preserved unpublished announcement is not B's candidate.
    @Test
    fun popupCandidatesPartitionedByOwner() {
        val pendingA = item(id = "pa").copy(
            cloudPublished = false, pendingOwnerUserId = "u_a"
        )
        val pendingB = item(id = "pb").copy(
            cloudPublished = false, pendingOwnerUserId = "u_b"
        )
        val published = item(id = "pub")
        AnnouncementScheduleStore.saveAnnouncement(context, pendingA)
        AnnouncementScheduleStore.saveAnnouncement(context, pendingB)
        AnnouncementScheduleStore.saveAnnouncement(context, published)
        AnnouncementScheduleStore.stampStoreOwner(context, "u_a")
        AnnouncementScheduleStore.stampStoreOwner(context, "u_b")

        val forB = AnnouncementScheduleStore
            .getActiveAnnouncementsAtForUser(context, now, "u_b")
            .map { it.id }
        assertTrue("pb" in forB)
        assertTrue("pub" in forB)
        assertFalse("pa" in forB)

        val forA = AnnouncementScheduleStore
            .getActiveAnnouncementsAtForUser(context, now, "u_a")
            .map { it.id }
        assertEquals(listOf("pa"), forA)

        // Signed out: no candidates at all.
        assertTrue(
            AnnouncementScheduleStore
                .getActiveAnnouncementsAtForUser(context, now, null)
                .isEmpty()
        )
    }

    // P2-2: sign-out clears the tray copy of a KEPT pending
    // item too (it survived and the next account could tap
    // it), while the pending item itself is preserved.
    @Test
    fun signOutClearsPendingTrayCopy() {
        val pending = item(id = "pend1").copy(
            cloudPublished = false, pendingOwnerUserId = "u_a"
        )
        AnnouncementScheduleStore.saveAnnouncement(context, pending)
        AnnouncementScheduleStore.stampStoreOwner(context, "u_a")
        val shown = AnnouncementNotificationHelper.showAnnouncementPushNotification(
            context = context, title = "T", body = "B",
            announcementId = "pend1"
        )
        assertTrue(shown)
        assertEquals(1, trayNotifications().size)

        WidgetAndFloatingBridge.setActiveUserId(context, null)
        AnnouncementScheduledDispatcher
            .clearScheduledAnnouncementsForSignOut(context, "u_a")

        assertTrue(trayNotifications().isEmpty())
        val kept = AnnouncementScheduleStore
            .getAnnouncementById(context, "pend1")
        assertNotNull(kept)
        assertEquals("u_a", kept!!.pendingOwnerUserId)
    }

    // P2-3: armFuture's paused branch must not clobber a
    // pending unpause/edit — including the production
    // version-0 pending copy — while a genuinely older
    // stamped pending edit is marked paused by a newer pause.
    @Test
    fun armFuturePauseDoesNotClobberPendingIntent() {
        val pendingUnpause = item(
            id = "fut1", version = 0L,
            startAtMillis = now + day, endAtMillis = now + 2 * day
        ).copy(needsRepush = true, pendingOwnerUserId = "u_a")
        AnnouncementScheduleStore.saveAnnouncement(context, pendingUnpause)
        AnnouncementScheduleStore.stampStoreOwner(context, "u_a")

        val cloudPaused = item(
            id = "fut1", version = now,
            startAtMillis = now + day, endAtMillis = now + 2 * day
        ).copy(active = false)
        val armed = AnnouncementScheduledDispatcher
            .armFutureCloudAnnouncements(context, listOf(cloudPaused), now)
        assertEquals(0, armed)
        val stored = AnnouncementScheduleStore
            .getAnnouncementById(context, "fut1")
        assertNotNull(stored)
        assertTrue(stored!!.active)
        assertTrue(stored.needsRepush)

        // Stamped pending edit OLDER than the pause: the pause
        // wins and the edit is preserved marked paused.
        val olderEdit = item(
            id = "fut2", version = now - 2 * day,
            startAtMillis = now + day, endAtMillis = now + 2 * day
        ).copy(needsRepush = true, pendingOwnerUserId = "u_a")
        AnnouncementScheduleStore.saveAnnouncement(context, olderEdit)
        AnnouncementScheduledDispatcher.armFutureCloudAnnouncements(
            context,
            listOf(
                item(
                    id = "fut2", version = now - day,
                    startAtMillis = now + day, endAtMillis = now + 2 * day
                ).copy(active = false)
            ),
            now
        )
        val storedOlder = AnnouncementScheduleStore
            .getAnnouncementById(context, "fut2")
        assertNotNull(storedOlder)
        assertFalse(storedOlder!!.active)
        assertTrue(storedOlder.needsRepush)
    }

    // P3-6: armFuture accounting — signed out arms (and
    // counts) nothing, and an item evicted by the cap on save
    // is not counted as armed.
    @Test
    fun armFutureAccountingIsHonest() {
        val future = item(
            id = "fut9", startAtMillis = now + day,
            endAtMillis = now + 2 * day
        )
        WidgetAndFloatingBridge.setActiveUserId(context, null)
        assertEquals(
            0,
            AnnouncementScheduledDispatcher
                .armFutureCloudAnnouncements(context, listOf(future), now)
        )
        assertNull(AnnouncementScheduleStore.getAnnouncementById(context, "fut9"))

        // Store full of pending work (cap-exempt): the future
        // published item is evicted by its own save, so it
        // armed nothing and must not be counted.
        WidgetAndFloatingBridge.setActiveUserId(context, "u_a")
        repeat(50) { i ->
            AnnouncementScheduleStore.saveAnnouncement(
                context,
                item(id = "p$i").copy(
                    cloudPublished = false, pendingOwnerUserId = "u_a"
                )
            )
        }
        assertEquals(
            0,
            AnnouncementScheduledDispatcher
                .armFutureCloudAnnouncements(context, listOf(future), now)
        )
        assertNull(AnnouncementScheduleStore.getAnnouncementById(context, "fut9"))
    }

    // P3-6: cap eviction keeps due items before far-future
    // ones; repeated identical saves churn nothing; a stale
    // versioned copy does not overwrite a newer stored copy.
    @Test
    fun capOrderingRepeatedSaveAndStaleVersion() {
        val due = item(id = "due", startAtMillis = now - day)
        val futures = (1..60).map { i ->
            item(
                id = "f$i",
                startAtMillis = now + i * day,
                endAtMillis = now + (i + 1) * day
            )
        }
        val capped = AnnouncementScheduleStore.capStoredAnnouncements(
            futures + due, maxItems = 50, nowMillis = now
        )
        assertEquals(50, capped.size)
        assertTrue(capped.any { it.id == "due" })
        assertTrue(capped.any { it.id == "f1" })
        assertFalse(capped.any { it.id == "f60" })

        // Repeated identical save: store unchanged.
        AnnouncementScheduleStore.saveAnnouncement(context, due)
        val before = AnnouncementScheduleStore.getAllAnnouncements(context)
        repeat(3) {
            AnnouncementScheduleStore.saveAnnouncement(
                context, due, preservePendingLocalEdit = true
            )
        }
        assertEquals(
            before,
            AnnouncementScheduleStore.getAllAnnouncements(context)
        )

        // Stale version with different content never overwrites.
        val newer = item(id = "v1", version = now, title = "New")
        AnnouncementScheduleStore.saveAnnouncement(context, newer)
        AnnouncementScheduleStore.saveAnnouncement(
            context,
            item(id = "v1", version = now - day, title = "Old"),
            preservePendingLocalEdit = true
        )
        assertEquals(
            "New",
            AnnouncementScheduleStore.getAnnouncementById(context, "v1")?.title
        )
        // Same content at the real (older) server version does
        // replace the provisional local stamp.
        AnnouncementScheduleStore.saveAnnouncement(
            context,
            item(id = "v1", version = now - 1000L, title = "New"),
            preservePendingLocalEdit = true
        )
        assertEquals(
            now - 1000L,
            AnnouncementScheduleStore
                .getAnnouncementById(context, "v1")?.updatedAtMillis
        )
    }

    // P3-7: midnight still-due is partitioned by owner and
    // ignores paused items; no uid arms nothing.
    @Test
    fun midnightStillDuePartitionedByOwner() {
        val pendingA = item(id = "ma").copy(
            cloudPublished = false, pendingOwnerUserId = "u_a"
        )
        val pausedB = item(id = "mb").copy(
            active = false, needsRepush = true,
            pendingOwnerUserId = "u_b"
        )
        AnnouncementScheduleStore.saveAnnouncement(context, pendingA)
        AnnouncementScheduleStore.saveAnnouncement(context, pausedB)
        AnnouncementScheduleStore.stampStoreOwner(context, "u_a")
        AnnouncementScheduleStore.stampStoreOwner(context, "u_b")

        assertTrue(
            AnnouncementScheduleStore
                .hasStillDueForMidnightRetry(context, "u_a", null, now)
        )
        assertFalse(
            AnnouncementScheduleStore
                .hasStillDueForMidnightRetry(context, "u_b", null, now)
        )
        assertFalse(
            AnnouncementScheduleStore
                .hasStillDueForMidnightRetry(context, null, null, now)
        )
        assertFalse(
            AnnouncementScheduleStore
                .hasStillDueForMidnightRetry(context, "u_a", "mb", now)
        )
    }

    // P3-7 + P2-4: signed out, the pending count is 0 (not
    // every account's queue), delete attempts no write, and
    // publish saves the item as its owner's pending work with
    // a provisional version stamp instead of writing.
    @Test
    fun signedOutCountDeletePublish() = runBlocking<Unit> {
        AnnouncementScheduleStore.saveAnnouncement(
            context,
            item(id = "pend9").copy(
                cloudPublished = false, pendingOwnerUserId = "u_a"
            )
        )
        AnnouncementScheduleStore.addPendingDelete(context, "del9", "u_a")
        assertEquals(0, repo().countPendingAnnouncementCloudWrites(context))

        assertTrue(repo().deleteAnnouncement("pend9").isFailure)

        val result = repo().scheduleOrPublishAnnouncement(
            context,
            item(id = "new9", version = 0L)
                .copy(pendingOwnerUserId = "u_a"),
            nowMillis = now
        )
        assertTrue(result.isFailure)
        val stored = AnnouncementScheduleStore
            .getAnnouncementById(context, "new9")
        assertNotNull(stored)
        assertFalse(stored!!.cloudPublished)
        assertEquals("u_a", stored.pendingOwnerUserId)
        // Provisional version stamp (P2-3 root fix).
        assertEquals(now, stored.updatedAtMillis)
    }
}
