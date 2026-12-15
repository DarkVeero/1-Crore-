package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementAudience
import com.example.announcements.AnnouncementAudienceContext
import com.example.announcements.AnnouncementFrequencyStore
import com.example.announcements.AnnouncementHistoryEntry
import com.example.announcements.AnnouncementHistoryStore
import com.example.announcements.AnnouncementItem
import com.example.announcements.AnnouncementNotificationHelper
import com.example.announcements.AnnouncementScheduleStore
import com.example.announcements.MilestoneAnnouncementManager
import com.example.data.GlobalCounterStats
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 5 Area C regression tests.
@RunWith(RobolectricTestRunner::class)
class AreaCRound5Test {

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

    // P1: pending-work count includes queued deletes (distinct ids).
    // The replay itself now runs before the retry loop's
    // pending-writes early return in DuroodRepository — a queue of
    // only deletes is no longer skipped (structural; the count is
    // the testable half).
    @Test
    fun pendingWorkCountIncludesDeletes() {
        val published = item(id = "pub")
        val unpublished = item(id = "unpub").copy(cloudPublished = false)
        val repush = item(id = "edit").copy(needsRepush = true)
        val items = listOf(published, unpublished, repush)

        assertEquals(2, AnnouncementScheduleStore.pendingWorkCount(items, emptySet()))
        // A queued delete with no pending writes still counts.
        assertEquals(
            1,
            AnnouncementScheduleStore.pendingWorkCount(listOf(published), setOf("gone"))
        )
        assertEquals(
            3,
            AnnouncementScheduleStore.pendingWorkCount(items, setOf("gone"))
        )
        // Same id pending as edit + delete is one announcement.
        assertEquals(
            2,
            AnnouncementScheduleStore.pendingWorkCount(items, setOf("edit"))
        )
        assertEquals(0, AnnouncementScheduleStore.pendingWorkCount(emptyList(), emptySet()))
    }

    // P2: expiry tombstone is version-aware — the owner's extended
    // newer version revives; the expired version stays dead; a
    // genuine delete stays permanent.
    @Test
    fun expiryTombstoneVersionAware() {
        val v1 = now - 2 * day
        val v2 = now - day
        AnnouncementHistoryStore.removeAnnouncementById(
            context, "u1", "exp1", expiryVersionMillis = v1
        )
        assertTrue(AnnouncementHistoryStore.isTombstoned(context, "u1", "exp1", v1))
        assertTrue(AnnouncementHistoryStore.isTombstoned(context, "u1", "exp1", v1 - 1))
        // Unstamped copy cannot prove it is the revival.
        assertTrue(AnnouncementHistoryStore.isTombstoned(context, "u1", "exp1", 0L))
        // Newer version (owner extension) flows.
        assertFalse(AnnouncementHistoryStore.isTombstoned(context, "u1", "exp1", v2))

        // Genuine delete: permanent at every version.
        AnnouncementHistoryStore.removeAnnouncementById(context, "u1", "del1")
        assertTrue(AnnouncementHistoryStore.isTombstoned(context, "u1", "del1", v2))
        assertTrue(
            AnnouncementHistoryStore.isTombstoned(context, "u1", "del1", Long.MAX_VALUE)
        )

        // History record: v1 refused, v2 recorded.
        AnnouncementHistoryStore.recordAnnouncement(
            context, "u1", item(id = "exp1", version = v1),
            AnnouncementHistoryStore.STATUS_SHOWN, now
        )
        assertTrue(
            AnnouncementHistoryStore.getHistoryNewestFirst(context, "u1")
                .none { it.announcement.id == "exp1" }
        )
        AnnouncementHistoryStore.recordAnnouncement(
            context, "u1", item(id = "exp1", version = v2),
            AnnouncementHistoryStore.STATUS_SHOWN, now
        )
        assertTrue(
            AnnouncementHistoryStore.getHistoryNewestFirst(context, "u1")
                .any { it.announcement.id == "exp1" }
        )
    }

    // P2: merge revival — expired v1 local entry drops, extended v2
    // cloud copy re-enters as RECEIVED; offline v2 local copy kept.
    @Test
    fun expiryTombstoneMergeRevival() {
        val v1 = now - 2 * day
        val v2 = now - day
        val tombstones = setOf("exp1:$v1")
        val localV1 = AnnouncementHistoryEntry(
            announcement = item(id = "exp1", version = v1, endAtMillis = now - day),
            recordedAtMillis = now - day,
            status = AnnouncementHistoryStore.STATUS_SHOWN
        )
        val cloudV2 = item(id = "exp1", version = v2, endAtMillis = now + day)

        val merged = AnnouncementHistoryStore.mergeWithCloudAnnouncements(
            localEntries = listOf(localV1),
            cloudAnnouncements = listOf(cloudV2),
            tombstonedIds = tombstones,
            nowMillis = now
        )
        assertEquals(1, merged.size)
        assertEquals(v2, merged.single().announcement.updatedAtMillis)
        assertEquals(AnnouncementHistoryStore.STATUS_RECEIVED, merged.single().status)

        // Same-version cloud copy stays dead.
        val mergedDead = AnnouncementHistoryStore.mergeWithCloudAnnouncements(
            localEntries = listOf(localV1),
            cloudAnnouncements = listOf(item(id = "exp1", version = v1)),
            tombstonedIds = tombstones,
            nowMillis = now
        )
        assertTrue(mergedDead.isEmpty())

        // Offline: extended local copy survives the expiry tombstone.
        val localV2 = AnnouncementHistoryEntry(
            announcement = cloudV2,
            recordedAtMillis = now,
            status = AnnouncementHistoryStore.STATUS_RECEIVED
        )
        val offline = AnnouncementHistoryStore.mergeWithCloudAnnouncements(
            localEntries = listOf(localV2),
            cloudAnnouncements = null,
            tombstonedIds = tombstones,
            nowMillis = now
        )
        assertEquals(1, offline.size)
    }

    // P2: a blocked stale delivery must not remove/block the newer
    // stored revival copy; permanent tombstone removes any copy.
    @Test
    fun staleDeliveryPreservesNewerStoredCopy() = runBlocking {
        val v1 = now - 2 * day
        val v2 = now - day
        val entries = setOf("exp1:$v1")
        assertFalse(
            AnnouncementHistoryStore.shouldRemoveStoredCopyForTombstone(entries, "exp1", v2)
        )
        assertTrue(
            AnnouncementHistoryStore.shouldRemoveStoredCopyForTombstone(entries, "exp1", v1)
        )
        assertTrue(
            AnnouncementHistoryStore.shouldRemoveStoredCopyForTombstone(entries, "exp1", null)
        )
        assertTrue(
            AnnouncementHistoryStore.shouldRemoveStoredCopyForTombstone(
                setOf("exp1"), "exp1", v2
            )
        )
        assertFalse(
            AnnouncementHistoryStore.shouldRemoveStoredCopyForTombstone(entries, "other", v2)
        )

        // End to end through the FCM handler: stored extended v2
        // (future window), expiry tombstone at v1, stale v1 delivery.
        AnnouncementHistoryStore.removeAnnouncementById(
            context, "u1", "exp1", expiryVersionMillis = v1
        )
        val storedV2 = item(
            id = "exp1", version = v2,
            startAtMillis = now + day, endAtMillis = now + 2 * day
        )
        AnnouncementScheduleStore.saveAnnouncement(context, storedV2)
        val handledStale = AnnouncementNotificationHelper.handleIncomingFcmAnnouncement(
            context = context,
            item = item(
                id = "exp1", version = v1,
                startAtMillis = now + day, endAtMillis = now + 2 * day
            ),
            nowMillis = now,
            userIdOverride = "u1",
            audienceContextOverride = AnnouncementAudienceContext()
        )
        assertFalse(handledStale)
        // The revival copy survives and its delivery is not blocked.
        assertEquals(
            v2,
            AnnouncementScheduleStore.getAnnouncementById(context, "exp1")
                ?.updatedAtMillis
        )
        assertFalse(AnnouncementScheduleStore.wasPushDispatched(context, "exp1", v2))

        // The extended v2 delivery itself is not tombstone-blocked:
        // a future v2 for a fresh expiry-tombstoned id is stored/armed.
        AnnouncementHistoryStore.removeAnnouncementById(
            context, "u1", "exp2", expiryVersionMillis = v1
        )
        AnnouncementNotificationHelper.handleIncomingFcmAnnouncement(
            context = context,
            item = item(
                id = "exp2", version = v2,
                startAtMillis = now + day, endAtMillis = now + 2 * day
            ),
            nowMillis = now,
            userIdOverride = "u1",
            audienceContextOverride = AnnouncementAudienceContext()
        )
        assertNotNull(AnnouncementScheduleStore.getAnnouncementById(context, "exp2"))

        // Same-version delivery of exp2's tombstone twin stays dead.
        AnnouncementHistoryStore.removeAnnouncementById(
            context, "u1", "exp3", expiryVersionMillis = v1
        )
        val handledDead = AnnouncementNotificationHelper.handleIncomingFcmAnnouncement(
            context = context,
            item = item(
                id = "exp3", version = v1,
                startAtMillis = now + day, endAtMillis = now + 2 * day
            ),
            nowMillis = now,
            userIdOverride = "u1",
            audienceContextOverride = AnnouncementAudienceContext()
        )
        assertFalse(handledDead)
        assertNull(AnnouncementScheduleStore.getAnnouncementById(context, "exp3"))
    }

    // P3: milestone id must be canonical — leading-zero / plus-sign
    // variants are not a second identity for the same milestone.
    @Test
    fun milestoneCanonicalIdOnly() {
        assertTrue(MilestoneAnnouncementManager.isMilestoneAnnouncementId("milestone_100000"))
        for (variant in listOf(
            "milestone_0100000", "milestone_+100000", "milestone_100000 ",
            " milestone_100000", "milestone_000100000"
        )) {
            assertFalse(
                "variant must not parse: '$variant'",
                MilestoneAnnouncementManager.isMilestoneAnnouncementId(variant)
            )
            assertNull(MilestoneAnnouncementManager.parseMilestoneThresholdFromId(variant))
            // Even crossed + stored copy: a variant tap is refused.
            assertFalse(
                MilestoneAnnouncementManager.isValidMilestoneTap(
                    variant, Long.MAX_VALUE, hasStoredCopy = true
                )
            )
            // Completing a variant records nothing.
            MilestoneAnnouncementManager.markMilestoneCompletedForUser(context, "u1", variant)
            assertFalse(
                MilestoneAnnouncementManager.isMilestoneCompletedForUser(
                    context, "u1", "milestone_100000"
                )
            )
        }

        // Legacy non-canonical completion stored by an older build is
        // normalised, not orphaned: canonical reads completed and the
        // milestone is no longer an eligible candidate.
        context.getSharedPreferences(
            "one_crore_milestone_announcements_prefs", Context.MODE_PRIVATE
        ).edit()
            .putStringSet("completed_milestones_u1", setOf("milestone_0100000"))
            .commit()
        assertEquals(
            setOf("milestone_100000"),
            MilestoneAnnouncementManager.getCompletedMilestoneIds(context, "u1")
        )
        assertTrue(
            MilestoneAnnouncementManager.isMilestoneCompletedForUser(
                context, "u1", "milestone_100000"
            )
        )
        val candidates = MilestoneAnnouncementManager.getEligibleMilestoneCandidates(
            context = context,
            userId = "u1",
            globalStats = GlobalCounterStats(
                totalCount = 100_000L, userCount = 1L, fetchedAtMillis = now
            ),
            nowMillis = now
        )
        assertTrue(candidates.none { it.id == "milestone_100000" })
    }
}
