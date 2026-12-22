package com.example

import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementAudience
import com.example.announcements.AnnouncementAudienceContext
import com.example.announcements.AnnouncementFrequencyStore
import com.example.announcements.AnnouncementHistoryStore
import com.example.announcements.AnnouncementItem
import com.example.announcements.AnnouncementNotificationHelper
import com.example.announcements.AnnouncementScheduleStore
import com.example.announcements.AnnouncementScheduledDispatcher
import com.example.data.local.AppDatabase
import com.example.widget.WidgetAndFloatingBridge
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows

// Round 8 Area C regression tests.
// Structural (not directly testable here): the FCM handler's
// owner re-check inside withDispatchLock (race window), the
// delete-failure restore calling reschedulePendingAnnouncements
// (the reschedule mechanism itself is tested below), and the
// repository retry/delete-replay per-item partition (same
// pendingOwnerOf rule the dispatch partition test exercises).
@RunWith(RobolectricTestRunner::class)
class AreaCRound8Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private val now = System.currentTimeMillis()
    private val day = 24L * 60 * 60 * 1000

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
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
        endAtMillis: Long = now + day
    ) = AnnouncementItem(
        id = id, title = "T", body = "B",
        startAtMillis = startAtMillis, endAtMillis = endAtMillis,
        targetAudience = AnnouncementAudience.ALL,
        updatedAtMillis = version
    )

    private fun scheduledAlarms() =
        Shadows.shadowOf(
            context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        ).scheduledAlarms

    private fun trayNotifications() =
        Shadows.shadowOf(
            context.getSystemService(Context.NOTIFICATION_SERVICE)
                as NotificationManager
        ).allNotifications

    // P2: per-item pending owner partition — A's and B's pending
    // work coexists; each dispatches only for its owner, and a
    // sign-out clear preserves both owners (items + deletes).
    @Test
    fun perItemPendingOwnerPartition() {
        val pendingA = item(id = "pa").copy(
            cloudPublished = false, pendingOwnerUserId = "u_a"
        )
        val pendingB = item(id = "pb").copy(
            needsRepush = true, pendingOwnerUserId = "u_b"
        )
        AnnouncementScheduleStore.saveAnnouncement(context, pendingA)
        AnnouncementScheduleStore.saveAnnouncement(context, pendingB)
        AnnouncementScheduleStore.addPendingDelete(context, "da", "u_a")
        AnnouncementScheduleStore.addPendingDelete(context, "db", "u_b")
        // Legacy stamp names A (A signed out first), store is B's.
        AnnouncementScheduleStore.stampStoreOwner(context, "u_a")
        AnnouncementScheduleStore.stampStoreOwner(context, "u_b")

        val store = AnnouncementScheduleStore
        assertTrue(store.isItemDispatchableForUser(pendingA, "u_a", "u_b", "u_a"))
        assertFalse(store.isItemDispatchableForUser(pendingA, "u_b", "u_b", "u_a"))
        assertTrue(store.isItemDispatchableForUser(pendingB, "u_b", "u_b", "u_a"))
        assertFalse(store.isItemDispatchableForUser(pendingB, "u_a", "u_b", "u_a"))
        // JSON round-trip keeps the per-item owner.
        assertEquals(
            "u_b",
            store.getAnnouncementById(context, "pb")?.pendingOwnerUserId
        )
        assertEquals(
            mapOf("da" to "u_a", "db" to "u_b"),
            store.getPendingDeleteOwners(context)
        )

        // B signs out: both pending items/deletes survive with
        // their own owners intact.
        AnnouncementScheduledDispatcher
            .clearScheduledAnnouncementsForSignOut(context, "u_b")
        assertEquals(
            "u_a",
            store.getAnnouncementById(context, "pa")?.pendingOwnerUserId
        )
        assertEquals(
            "u_b",
            store.getAnnouncementById(context, "pb")?.pendingOwnerUserId
        )
        assertEquals(
            mapOf("da" to "u_a", "db" to "u_b"),
            store.getPendingDeleteOwners(context)
        )
    }

    // P2: B stamping the store must not adopt A's unstamped
    // legacy pending work while A's stamp is preserved.
    @Test
    fun stampStoreOwnerDoesNotAdoptOtherAccountsLegacyPending() {
        AnnouncementScheduleStore.stampStoreOwner(context, "u_a")
        // Unstamped legacy item lands after (pre-stamp build data).
        val legacy = item(id = "legacy").copy(cloudPublished = false)
        AnnouncementScheduleStore.saveAnnouncement(context, legacy)
        // saveAnnouncement stamped it u_a (store owner, legacy
        // stamp agrees) — that IS the attribution. Now B arrives:
        AnnouncementScheduleStore.stampStoreOwner(context, "u_b")
        val stored = AnnouncementScheduleStore.getAnnouncementById(context, "legacy")
        assertEquals("u_a", stored?.pendingOwnerUserId)
        assertFalse(
            AnnouncementScheduleStore.isItemDispatchableForUser(
                stored!!, "u_b", "u_b", "u_a"
            )
        )
        assertTrue(
            AnnouncementScheduleStore.isItemDispatchableForUser(
                stored, "u_a", "u_b", "u_a"
            )
        )
    }

    // P3: unstamped pending work is stamped with the signing-out
    // uid — the next account cannot adopt it.
    @Test
    fun unstampedPendingStampedWithSigningOutUid() {
        val pending = item(id = "pend").copy(cloudPublished = false)
        AnnouncementScheduleStore.saveAnnouncement(context, pending)
        AnnouncementScheduleStore.addPendingDelete(context, "gone")
        assertNull(AnnouncementScheduleStore.storeOwnerUserId(context))
        assertNull(AnnouncementScheduleStore.pendingOwnerUserId(context))

        AnnouncementScheduledDispatcher
            .clearScheduledAnnouncementsForSignOut(context, "u_out")

        val stored = AnnouncementScheduleStore.getAnnouncementById(context, "pend")
        assertEquals("u_out", stored?.pendingOwnerUserId)
        assertEquals(
            mapOf("gone" to "u_out"),
            AnnouncementScheduleStore.getPendingDeleteOwners(context)
        )
        assertEquals(
            "u_out",
            AnnouncementScheduleStore.pendingOwnerUserId(context)
        )

        // Next account stamps the store: still u_out's work.
        AnnouncementScheduleStore.stampStoreOwner(context, "u_next")
        val after = AnnouncementScheduleStore.getAnnouncementById(context, "pend")
        assertEquals("u_out", after?.pendingOwnerUserId)
        assertFalse(
            AnnouncementScheduleStore.isItemDispatchableForUser(
                after!!, "u_next", "u_next", "u_out"
            )
        )
    }

    // P3: the paused branch stamps — a pending edit preserved by
    // a pause carries its owner (legacy stamp attribution), and
    // scheduleOrDispatch's paused branch no longer bypasses the
    // owner guard signed out.
    @Test
    fun pausedBranchStampsPendingOwner() {
        AnnouncementScheduleStore.stampStoreOwner(context, "u_a")
        AnnouncementScheduleStore.stampStoreOwner(context, "u_b")
        // A's unstamped legacy pending edit, active.
        val pending = item(id = "pp").copy(cloudPublished = false)
        AnnouncementScheduleStore.saveAnnouncement(context, pending)
        assertEquals(
            "",
            AnnouncementScheduleStore.getAnnouncementById(context, "pp")
                ?.pendingOwnerUserId
        )

        val preserved = AnnouncementScheduleStore
            .removeAnnouncementPreservingPending(context, "pp", now)
        assertTrue(preserved)
        val stored = AnnouncementScheduleStore.getAnnouncementById(context, "pp")
        assertEquals(false, stored?.active)
        assertEquals("u_a", stored?.pendingOwnerUserId)

        // Signed out, the paused branch arms nothing and the
        // preserved edit survives stamped.
        WidgetAndFloatingBridge.setActiveUserId(context, null)
        AnnouncementScheduledDispatcher.scheduleOrDispatchAnnouncement(
            context, stored!!, now
        )
        assertTrue(scheduledAlarms().isEmpty())
        assertEquals(
            "u_a",
            AnnouncementScheduleStore.getAnnouncementById(context, "pp")
                ?.pendingOwnerUserId
        )
    }

    // P2: future cloud arm after re-login — the sign-out clear
    // removed the future copy + alarm; the cloud fetch's
    // futureItems re-store and re-arm it. Paused future items
    // mint nothing; signed out nothing arms.
    @Test
    fun futureCloudArmAfterRelogin() {
        val future = item(
            id = "fut1", startAtMillis = now + day, endAtMillis = now + 2 * day
        )
        AnnouncementScheduledDispatcher
            .scheduleOrDispatchAnnouncement(context, future, now)
        assertTrue(scheduledAlarms().isNotEmpty())

        // Sign out: copy + alarm gone.
        WidgetAndFloatingBridge.setActiveUserId(context, null)
        AnnouncementScheduledDispatcher
            .clearScheduledAnnouncementsForSignOut(context, "u_a")
        assertNull(AnnouncementScheduleStore.getAnnouncementById(context, "fut1"))
        assertTrue(scheduledAlarms().isEmpty())

        // Signed out, a cloud arm attempt stores/arms nothing.
        AnnouncementScheduledDispatcher.armFutureCloudAnnouncements(
            context, listOf(future), now
        )
        assertNull(AnnouncementScheduleStore.getAnnouncementById(context, "fut1"))
        assertTrue(scheduledAlarms().isEmpty())

        // Re-login + cloud fetch: future item re-armed; a paused
        // future item is not stored.
        WidgetAndFloatingBridge.setActiveUserId(context, "u_a")
        val pausedFuture = item(
            id = "fut2", startAtMillis = now + day, endAtMillis = now + 2 * day
        ).copy(active = false)
        val armed = AnnouncementScheduledDispatcher.armFutureCloudAnnouncements(
            context, listOf(future, pausedFuture), now
        )
        assertEquals(1, armed)
        assertEquals(
            "fut1",
            AnnouncementScheduleStore.getAnnouncementById(context, "fut1")?.id
        )
        assertNull(AnnouncementScheduleStore.getAnnouncementById(context, "fut2"))
        assertTrue(scheduledAlarms().isNotEmpty())
    }

    // P3: notify() re-checks sign-out — no tray post under the
    // signed-out marker even when called directly.
    @Test
    fun notifyRechecksSignOut() {
        WidgetAndFloatingBridge.setActiveUserId(context, null)
        val shown = AnnouncementNotificationHelper.showAnnouncementPushNotification(
            context = context,
            title = "T",
            body = "B",
            announcementId = "n1"
        )
        assertFalse(shown)
        assertTrue(trayNotifications().isEmpty())
    }

    // P2: the FCM handler itself is owner-guarded — signed out
    // (marker set, no override) it posts nothing and the armed
    // store copy is torn down instead of firing later.
    @Test
    fun fcmHandlerBlockedSignedOut() = runBlocking<Unit> {
        val due = item(id = "due1")
        AnnouncementScheduleStore.saveAnnouncement(context, due)
        AnnouncementScheduleStore.stampStoreOwner(context, "u_a")
        WidgetAndFloatingBridge.setActiveUserId(context, null)

        val handled = AnnouncementNotificationHelper.handleIncomingFcmAnnouncement(
            context = context,
            item = due,
            nowMillis = now,
            audienceContextOverride = AnnouncementAudienceContext()
        )

        assertFalse(handled)
        assertNull(AnnouncementScheduleStore.getAnnouncementById(context, "due1"))
        assertTrue(trayNotifications().isEmpty())
    }

    // P2: dispatch partition end to end — B's dispatch run posts
    // B's pending item only; A's stays undispatched for A.
    @Test
    fun dispatchPartitionsPendingByOwner() = runBlocking<Unit> {
        val pendingA = item(id = "da1").copy(
            cloudPublished = false, pendingOwnerUserId = "u_a"
        )
        val pendingB = item(id = "db1").copy(
            cloudPublished = false, pendingOwnerUserId = "u_b"
        )
        AnnouncementScheduleStore.saveAnnouncement(context, pendingA)
        AnnouncementScheduleStore.saveAnnouncement(context, pendingB)
        AnnouncementScheduleStore.stampStoreOwner(context, "u_a")
        AnnouncementScheduleStore.stampStoreOwner(context, "u_b")
        // Identity seam: with Firebase initialised and
        // signed out in the test sandbox, resolveUserId
        // returns FALLBACK_USER_ID despite the override
        // (verifiedUserId refuses an override that does
        // not match the signed-in uid), and the tray
        // gate requires the stored active uid to agree
        // with the resolved one. Stamp the fallback so
        // the post is judged on the owner partition,
        // not on the sandbox identity.
        WidgetAndFloatingBridge.setActiveUserId(
            context, WidgetAndFloatingBridge.FALLBACK_USER_ID
        )

        val dispatched = AnnouncementScheduledDispatcher.dispatchDueAnnouncements(
            context, nowMillis = now, db = db, userIdOverride = "u_b"
        )

        assertEquals(1, dispatched)
        assertTrue(
            AnnouncementScheduleStore.wasPushDispatched(
                context, "db1", pendingB.updatedAtMillis
            )
        )
        assertFalse(
            AnnouncementScheduleStore.wasPushDispatched(
                context, "da1", pendingA.updatedAtMillis
            )
        )
        assertEquals(1, trayNotifications().size)
    }

    // P3: delete-failure reschedule mechanism — an alarm consumed
    // during the deletion (blocked dispatch) is re-armed by
    // reschedulePendingAnnouncements, which the restore path now
    // calls (structural wiring in MainViewModel).
    @Test
    fun rescheduleRearmsConsumedAlarm() {
        val future = item(
            id = "fut9", startAtMillis = now + day, endAtMillis = now + 2 * day
        )
        AnnouncementScheduledDispatcher
            .scheduleOrDispatchAnnouncement(context, future, now)
        assertTrue(scheduledAlarms().isNotEmpty())

        // Alarm fired/consumed while deletion blocked dispatch.
        AnnouncementScheduledDispatcher.cancelAlarmOnly(context, "fut9")
        assertTrue(scheduledAlarms().isEmpty())

        AnnouncementScheduledDispatcher.reschedulePendingAnnouncements(context, now)
        assertTrue(scheduledAlarms().isNotEmpty())
    }
}
