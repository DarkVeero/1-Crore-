package com.example

import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementAudience
import com.example.announcements.AnnouncementAudienceContext
import com.example.announcements.AnnouncementFrequencyStore
import com.example.announcements.AnnouncementHistoryStore
import com.example.announcements.AnnouncementItem
import com.example.announcements.AnnouncementScheduleStore
import com.example.announcements.AnnouncementScheduledDispatcher
import com.example.announcements.MilestoneAnnouncementManager
import com.example.notifications.ReminderScheduler
import com.example.qa.runCatchingCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows

// Round 6 Area C regression tests.
@RunWith(RobolectricTestRunner::class)
class AreaCRound6Test {

    private lateinit var context: Context
    private val now = System.currentTimeMillis()
    private val day = 24L * 60 * 60 * 1000

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        AnnouncementFrequencyStore.resetForTest(context)
        AnnouncementScheduleStore.resetForTest(context)
        AnnouncementHistoryStore.resetForTest(context)
        MilestoneAnnouncementManager.resetForTest(context)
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

    // P1: the pending-delete replay purge — store copy, alarm,
    // history entry and tray copy all go. (Publish-success removing
    // the queued delete is structural in DuroodRepository: an
    // uncontested successful publish/retry drops the queue entry.)
    @Test
    fun replayPurgeRemovesLocalAlarmHistoryTray() {
        val future = item(
            id = "gone1",
            startAtMillis = now + day,
            endAtMillis = now + 2 * day
        )
        AnnouncementScheduledDispatcher.scheduleOrDispatchAnnouncement(context, future, now)
        assertEquals(
            "gone1",
            AnnouncementScheduleStore.getAnnouncementById(context, "gone1")?.id
        )
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        assertTrue(Shadows.shadowOf(alarmManager).scheduledAlarms.isNotEmpty())

        AnnouncementHistoryStore.recordAnnouncement(
            context, "u1", future, AnnouncementHistoryStore.STATUS_SHOWN, now
        )
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(
            "gone1".hashCode() + 4000,
            androidx.core.app.NotificationCompat.Builder(context, "test")
                .setContentTitle("T")
                .setSmallIcon(android.R.drawable.ic_dialog_info).build()
        )
        assertEquals(1, Shadows.shadowOf(nm).allNotifications.size)

        AnnouncementScheduledDispatcher.purgeDeletedAnnouncementLocally(context, "u1", "gone1")

        assertNull(AnnouncementScheduleStore.getAnnouncementById(context, "gone1"))
        assertTrue(Shadows.shadowOf(alarmManager).scheduledAlarms.isEmpty())
        assertTrue(
            AnnouncementHistoryStore.getHistoryNewestFirst(context, "u1")
                .none { it.announcement.id == "gone1" }
        )
        assertTrue(Shadows.shadowOf(nm).allNotifications.isEmpty())
        // Genuine delete tombstone: permanent.
        assertTrue(AnnouncementHistoryStore.isTombstoned(context, "u1", "gone1", now + day))
    }

    // P2: pause preserve pending unpause — version compare. A
    // pending active copy stamped newer than the pause survives
    // untouched; a newer (or unversioned) pause still retracts it
    // to paused-but-preserved.
    @Test
    fun pausePreservesNewerPendingUnpause() {
        val v1 = now - 2 * day
        val v2 = now - day
        val pendingUnpause = item(id = "p1", version = v2).copy(needsRepush = true)
        AnnouncementScheduleStore.saveAnnouncement(context, pendingUnpause)

        // Stale pause (v1) must not clobber the pending unpause (v2).
        assertTrue(
            AnnouncementScheduleStore.removeAnnouncementPreservingPending(context, "p1", v1)
        )
        val afterStale = AnnouncementScheduleStore.getAnnouncementById(context, "p1")
        assertEquals(true, afterStale?.active)
        assertEquals(true, afterStale?.needsRepush)

        // Newer pause wins: preserved, marked paused.
        assertTrue(
            AnnouncementScheduleStore.removeAnnouncementPreservingPending(context, "p1", now)
        )
        assertEquals(
            false,
            AnnouncementScheduleStore.getAnnouncementById(context, "p1")?.active
        )

        // Unversioned pause keeps the old retract behaviour.
        AnnouncementScheduleStore.saveAnnouncement(context, pendingUnpause)
        assertTrue(
            AnnouncementScheduleStore.removeAnnouncementPreservingPending(context, "p1", 0L)
        )
        assertEquals(
            false,
            AnnouncementScheduleStore.getAnnouncementById(context, "p1")?.active
        )
    }

    // P2: bootstrap still-active — the shared rule keeps an
    // on-screen popup while it is still active; paused / acted /
    // urgent-preempted / expired all release it.
    @Test
    fun stillActiveShownCandidateRule() {
        val audience = AnnouncementAudienceContext(
            todayCount = 0L, dailyTarget = 100, lastActiveAtMillis = now
        )
        val shown = item(id = "s1")
        fun still(
            candidates: List<AnnouncementItem>,
            urgent: Boolean = false,
            acted: Boolean = false
        ) = AnnouncementFrequencyStore.stillActiveShownCandidate(
            shown = shown,
            candidates = candidates,
            nowMillis = now,
            audienceContext = audience,
            hasNewerUrgentCandidate = urgent,
            hasActedOnVersion = { acted }
        )

        assertEquals("s1", still(listOf(shown))?.id)
        assertNull(still(listOf(shown.copy(active = false))))
        assertNull(still(listOf(shown), urgent = true))
        assertNull(still(listOf(shown), acted = true))
        assertNull(still(listOf(shown.copy(endAtMillis = now - 1))))
        assertNull(still(emptyList()))
        assertNull(
            AnnouncementFrequencyStore.stillActiveShownCandidate(
                shown = null,
                candidates = listOf(shown),
                nowMillis = now,
                audienceContext = audience,
                hasNewerUrgentCandidate = false,
                hasActedOnVersion = { false }
            )
        )
        // Milestone shown copy survives with no candidate match.
        val milestone = item(id = "milestone_100000")
        assertEquals(
            "milestone_100000",
            AnnouncementFrequencyStore.stillActiveShownCandidate(
                shown = milestone,
                candidates = emptyList(),
                nowMillis = now,
                audienceContext = audience,
                hasNewerUrgentCandidate = false,
                hasActedOnVersion = { false }
            )?.id
        )
    }

    // P3: unstamped expiry is not permanent — it blocks only
    // unstamped copies; any stamped owner extension flows. A
    // genuine delete stays permanent.
    @Test
    fun unstampedExpiryNotPermanent() {
        AnnouncementHistoryStore.removeAnnouncementById(
            context, "u1", "exp0", expiryVersionMillis = 0L, isExpiryPurge = true
        )
        assertTrue(AnnouncementHistoryStore.isTombstoned(context, "u1", "exp0", 0L))
        assertFalse(AnnouncementHistoryStore.isTombstoned(context, "u1", "exp0", 1L))
        assertFalse(AnnouncementHistoryStore.isTombstoned(context, "u1", "exp0", now))
        // Stored form is versioned, never the bare permanent id.
        assertTrue(
            AnnouncementHistoryStore.getTombstonedIds(context, "u1").contains("exp0:0")
        )
        // A newer stored copy is not removed for this tombstone.
        assertFalse(
            AnnouncementHistoryStore.shouldRemoveStoredCopyForTombstone(
                setOf("exp0:0"), "exp0", now
            )
        )
        assertTrue(
            AnnouncementHistoryStore.shouldRemoveStoredCopyForTombstone(
                setOf("exp0:0"), "exp0", 0L
            )
        )

        AnnouncementHistoryStore.removeAnnouncementById(context, "u1", "del0")
        assertTrue(AnnouncementHistoryStore.isTombstoned(context, "u1", "del0", now))
        assertTrue(
            AnnouncementHistoryStore.getTombstonedIds(context, "u1").contains("del0")
        )
    }

    // P3: reminder setup fallback — the profile is the truth when
    // it exists; the saved-config fallback only covers no-profile.
    @Test
    fun reminderSetupFallbackResolution() {
        // Profile says setup NOT completed: a saved config for the
        // same uid (possibly written by evaluate itself) must not
        // override it.
        assertFalse(ReminderScheduler.resolveSetupCompleted(false, "u1", "u1"))
        assertTrue(ReminderScheduler.resolveSetupCompleted(true, null, "u1"))
        // No profile: own saved config qualifies, another's does not.
        assertTrue(ReminderScheduler.resolveSetupCompleted(null, "u1", "u1"))
        assertFalse(ReminderScheduler.resolveSetupCompleted(null, "other", "u1"))
        assertFalse(ReminderScheduler.resolveSetupCompleted(null, null, "u1"))
    }

    // P3: legacy milestone normalize stored — the completed set is
    // rewritten canonically, stored copies reload canonical, and
    // the dispatched guard folds the variant.
    @Test
    fun legacyMilestoneNormalizesStored() {
        val prefs = context.getSharedPreferences(
            "one_crore_milestone_announcements_prefs", Context.MODE_PRIVATE
        )
        prefs.edit()
            .putStringSet("completed_milestones_u1", setOf("milestone_0100000"))
            .commit()
        assertEquals(
            setOf("milestone_100000"),
            MilestoneAnnouncementManager.getCompletedMilestoneIds(context, "u1")
        )
        // Written back — storage itself is canonical now.
        // Cluster A reclassify (stale leg, proof): Round 42
        // segmented the completed key — the write-back lands
        // on completed_milestones_v2_<segment> and REMOVES
        // the legacy key, so the old assert (canonical set
        // under the legacy key) contradicts the current
        // storage contract. Assert the v2 slot + legacy gone.
        assertEquals(
            setOf("milestone_100000"),
            prefs.getStringSet(
                MilestoneAnnouncementManager.completedKey("u1"),
                emptySet()
            )
        )
        assertFalse(prefs.contains("completed_milestones_u1"))

        // Stored schedule copy under the legacy id reloads canonical.
        AnnouncementScheduleStore.saveAnnouncement(context, item(id = "milestone_0100000"))
        assertEquals(
            listOf("milestone_100000"),
            AnnouncementScheduleStore.getAllAnnouncements(context).map { it.id }
        )

        // Dispatched guard: legacy mark blocks the canonical id and
        // is stored canonically.
        AnnouncementScheduleStore.markPushDispatched(context, "milestone_+1000000", now)
        assertTrue(
            AnnouncementScheduleStore.wasPushDispatched(context, "milestone_1000000", now)
        )
        val guardPrefs = context.getSharedPreferences(
            "one_crore_scheduled_announcements_prefs", Context.MODE_PRIVATE
        )
        val guard = guardPrefs.getStringSet("dispatched_push_announcement_ids", emptySet())
        assertTrue(guard?.contains("milestone_1000000:$now") == true)
        assertTrue(guard?.none { it.contains("+") } == true)
    }

    // P3: cancellation — runCatchingCancellable rethrows
    // CancellationException, soft-fails everything else.
    @Test
    fun cancellableRunCatchingRethrowsCancellation() = runBlocking {
        assertEquals(7, runCatchingCancellable { 7 }.getOrNull())
        assertTrue(
            runCatchingCancellable<Int> { throw IllegalStateException("x") }.isFailure
        )
        try {
            runCatchingCancellable<Int> { throw CancellationException("stop") }
            fail("CancellationException must propagate")
        } catch (e: CancellationException) {
            assertEquals("stop", e.message)
        }
    }
}
