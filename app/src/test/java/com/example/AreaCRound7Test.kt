package com.example

import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementAudience
import com.example.announcements.AnnouncementFrequencyStore
import com.example.announcements.AnnouncementHistoryStore
import com.example.announcements.AnnouncementItem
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

// Round 7 Area C regression tests.
// P3 (Ask topic Back) is structural: all three Back handlers
// (QA topic, topic entry, book topic) call
// supersedeInFlightAskWork(), which bumps the shared token and
// resets isSearching/topicLoading/topicEntryLoading/
// bookTopicLoading/duroodLoading — the book topic Back bumped
// nothing before, and the QA topic Back reset one flag only.
@RunWith(RobolectricTestRunner::class)
class AreaCRound7Test {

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
        WidgetAndFloatingBridge.setActiveUserId(context, "u_owner")
    }

    @After
    fun tearDown() {
        // Never leak the signed-out marker into another test.
        WidgetAndFloatingBridge.setActiveUserId(context, "u_owner")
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

    // P2: sign-out teardown — dispatchable copies, alarms, retry
    // attempts and dispatched guards go; pending owner work
    // (unpublished edit + queued delete) survives under its
    // owner stamp.
    @Test
    fun signOutClearRemovesDispatchableKeepsPendingCancelsAlarms() {
        val future = item(
            id = "pub1", startAtMillis = now + day, endAtMillis = now + 2 * day
        )
        AnnouncementScheduledDispatcher.scheduleOrDispatchAnnouncement(context, future, now)
        val pending = item(id = "pend1").copy(cloudPublished = false)
        AnnouncementScheduleStore.saveAnnouncement(context, pending)
        AnnouncementScheduleStore.addPendingDelete(context, "del1")
        AnnouncementScheduleStore.markPushDispatched(context, "pub1", future.updatedAtMillis)
        AnnouncementScheduleStore.stampStoreOwner(context, "u_owner")
        AnnouncementScheduledDispatcher.scheduleRetryAlarm(context, "pend1", now)
        assertTrue(scheduledAlarms().isNotEmpty())

        AnnouncementScheduledDispatcher.clearScheduledAnnouncementsForSignOut(context)

        assertNull(AnnouncementScheduleStore.getAnnouncementById(context, "pub1"))
        assertEquals(
            "pend1",
            AnnouncementScheduleStore.getAnnouncementById(context, "pend1")?.id
        )
        assertEquals(
            setOf("del1"),
            AnnouncementScheduleStore.getPendingDeletes(context)
        )
        assertFalse(
            AnnouncementScheduleStore.wasPushDispatched(
                context, "pub1", future.updatedAtMillis
            )
        )
        assertNull(AnnouncementScheduleStore.storeOwnerUserId(context))
        assertEquals(
            "u_owner",
            AnnouncementScheduleStore.pendingOwnerUserId(context)
        )
        assertTrue(scheduledAlarms().isEmpty())
    }

    // P2: a due announcement does not dispatch signed out — no
    // post, and the armed state is torn down instead of firing
    // into the fallback user.
    @Test
    fun dispatchBlockedSignedOut() = runBlocking<Unit> {
        val due = item(id = "due1")
        AnnouncementScheduleStore.saveAnnouncement(context, due)
        AnnouncementScheduleStore.stampStoreOwner(context, "u_owner")
        WidgetAndFloatingBridge.setActiveUserId(context, null)

        val dispatched = AnnouncementScheduledDispatcher.dispatchDueAnnouncements(
            context, nowMillis = now, db = db
        )

        assertEquals(0, dispatched)
        assertNull(AnnouncementScheduleStore.getAnnouncementById(context, "due1"))
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE)
            as NotificationManager
        assertTrue(Shadows.shadowOf(nm).allNotifications.isEmpty())
    }

    // P2: account switch — ensureStoreOwner clears the previous
    // account's dispatchable copies and alarms, stamps the new
    // account, and the preserved pending edit stays blocked for
    // the new account while remaining dispatchable for its owner.
    @Test
    fun accountSwitchClearsAndBlocksPending() {
        val future = item(
            id = "pub2", startAtMillis = now + day, endAtMillis = now + 2 * day
        )
        AnnouncementScheduledDispatcher.scheduleOrDispatchAnnouncement(context, future, now)
        val pending = item(id = "pend2").copy(needsRepush = true)
        AnnouncementScheduleStore.saveAnnouncement(context, pending)
        AnnouncementScheduleStore.stampStoreOwner(context, "u_owner")
        assertTrue(scheduledAlarms().isNotEmpty())

        val check = AnnouncementScheduledDispatcher.ensureStoreOwner(
            context, forDispatch = false, uidOverride = "u_other"
        )

        assertEquals(
            AnnouncementScheduledDispatcher.StoreOwnerCheck.Allowed("u_other"),
            check
        )
        assertNull(AnnouncementScheduleStore.getAnnouncementById(context, "pub2"))
        assertEquals(
            "pend2",
            AnnouncementScheduleStore.getAnnouncementById(context, "pend2")?.id
        )
        assertEquals("u_other", AnnouncementScheduleStore.storeOwnerUserId(context))
        assertEquals(
            "u_owner",
            AnnouncementScheduleStore.pendingOwnerUserId(context)
        )
        assertTrue(scheduledAlarms().isEmpty())
        assertFalse(
            AnnouncementScheduleStore.isItemDispatchableForUser(
                pending, "u_other", "u_other", "u_owner"
            )
        )
        assertTrue(
            AnnouncementScheduleStore.isItemDispatchableForUser(
                pending, "u_owner", "u_other", "u_owner"
            )
        )
    }

    // P2: the dispatchable matrix — published copies follow the
    // store owner, pending work follows the pending owner, blank
    // (legacy) stamps adopt, no user never dispatches.
    @Test
    fun dispatchableMatrix() {
        val published = item(id = "m1")
        val pending = item(id = "m2").copy(cloudPublished = false)
        val store = AnnouncementScheduleStore
        assertTrue(store.isItemDispatchableForUser(published, "u_a", "u_a", "u_b"))
        assertFalse(store.isItemDispatchableForUser(published, "u_b", "u_a", "u_b"))
        assertTrue(store.isItemDispatchableForUser(pending, "u_b", "u_a", "u_b"))
        assertFalse(store.isItemDispatchableForUser(pending, "u_a", "u_a", "u_b"))
        assertTrue(store.isItemDispatchableForUser(published, "u_a", null, null))
        assertTrue(store.isItemDispatchableForUser(pending, "u_a", null, null))
        assertFalse(store.isItemDispatchableForUser(published, null, "u_a", "u_a"))
        assertFalse(store.isItemDispatchableForUser(pending, "", "u_a", "u_a"))
    }

    // P2: signed out, scheduleOrDispatch saves/arms nothing,
    // the retry alarm does not arm, and reschedule tears down a
    // store copy that was saved directly.
    @Test
    fun signedOutScheduleRetryRescheduleBlocked() {
        WidgetAndFloatingBridge.setActiveUserId(context, null)
        val future = item(
            id = "pub3", startAtMillis = now + day, endAtMillis = now + 2 * day
        )
        AnnouncementScheduledDispatcher.scheduleOrDispatchAnnouncement(context, future, now)
        assertNull(AnnouncementScheduleStore.getAnnouncementById(context, "pub3"))
        assertTrue(scheduledAlarms().isEmpty())

        AnnouncementScheduledDispatcher.scheduleRetryAlarm(context, "pub3", now)
        assertTrue(scheduledAlarms().isEmpty())

        AnnouncementScheduleStore.saveAnnouncement(context, future)
        AnnouncementScheduledDispatcher.reschedulePendingAnnouncements(context, now)
        assertNull(AnnouncementScheduleStore.getAnnouncementById(context, "pub3"))
        assertTrue(scheduledAlarms().isEmpty())
    }
}
