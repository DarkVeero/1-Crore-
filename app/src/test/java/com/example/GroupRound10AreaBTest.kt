package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.groups.GroupCelebrationStore
import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupPeriodKind
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.groups.InviteLink
import com.example.groups.dropFutureGroupDays
import com.example.groups.sanitizeGroupMemberDays
import java.time.LocalDate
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

/**
 * Round 10 Area B (groups/history/share) regression tests.
 * Landing page, share-sheet survival, clipboard rerun and
 * the refresh batch recount are UI/network paths covered
 * by trace review; the pure and prefs-level fixes are
 * pinned here.
 */
@RunWith(RobolectricTestRunner::class)
class GroupRound10AreaBTest {

    private lateinit var context: Context
    private val today: LocalDate = LocalDate.now()
    private val todayKey: String = today.toString()
    private val weekKey: String = GroupLogic.currentIsoWeekKey(today)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        GroupRepository.resetForTest(context)
        GroupCelebrationStore.resetForTest(context)
    }

    @After
    fun tearDown() {
        GroupRepository.resetForTest(context)
        GroupCelebrationStore.resetForTest(context)
    }

    private fun member(
        userId: String = "a",
        todayCount: Long = 0L,
        lifetime: Long = 0L,
        weekly: Long = 0L,
        updatedAt: Long = 100L
    ) = GroupMemberProgress(
        userId = userId,
        displayName = userId,
        todayCount = todayCount,
        todayDateKey = todayKey,
        lifetimeTotalCount = lifetime,
        weeklyCount = weekly,
        weeklyDateKey = weekKey,
        updatedAtMillis = updatedAt
    )

    private fun group(
        id: String = "grp_r10b",
        members: List<GroupMemberProgress> = listOf(member()),
        weeklyTarget: Long? = null,
        periodKind: GroupPeriodKind = GroupPeriodKind.WEEK
    ) = GroupItem(
        id = id,
        name = "Halqa",
        inviteCode = "ABC234",
        type = GroupType.MAIN_DUROOD,
        creatorUserId = "a",
        ownerUserIds = listOf("a"),
        members = members,
        serverTotalCount = null,
        createdAtMillis = 1_700_000_000_000L,
        updatedAtMillis = 100L,
        weeklyTargetCount = weeklyTarget,
        targetPeriodKind = periodKind
    )

    // P1-1: an unmoved local row adopts the pushed row
    // exactly; counted-field equality ignores the max+1
    // stamp, so SYNCED can hold and dirty clears.
    @Test
    fun pushedRow_winsOverDirtyPreservation() {
        val snapshot = member(todayCount = 5L, lifetime = 5L, weekly = 5L)
        val pushed = snapshot.copy(updatedAtMillis = 101L)
        assertTrue(GroupRepository.memberStatsEqual(snapshot, pushed))
        assertEquals(
            pushed,
            GroupRepository.reconcilePushedMemberRow(snapshot, snapshot, pushed)
        )

        // Mid-push tap: only the movement rides on the
        // pushed row (cloud base had 10 from another device).
        val moved = member(todayCount = 7L, lifetime = 7L, weekly = 7L, updatedAt = 150L)
        val cloudPushed = member(
            todayCount = 15L, lifetime = 15L, weekly = 15L, updatedAt = 101L
        )
        val reconciled = GroupRepository.reconcilePushedMemberRow(
            moved, snapshot, cloudPushed
        )
        assertEquals(17L, reconciled.lifetimeTotalCount)
        assertEquals(17L, reconciled.todayCount)
        assertEquals(17L, reconciled.weeklyCount)
        assertFalse(GroupRepository.memberStatsEqual(reconciled, cloudPushed))

        // Merge-back: dirty preservation must not restore
        // the pre-push row over the pushed result.
        val local = group(members = listOf(snapshot))
        val remote = group(members = listOf(pushed))
        val merged = GroupRepository.mergeRemoteAndLocalGroup(
            local, remote,
            dirtyUserIds = setOf("a"),
            pushedSnapshotMember = snapshot
        )
        assertEquals(pushed, merged.members.first())
    }

    // P2-4: baseline advances on adoption even when
    // local == remote, and for members other than the
    // refreshing user.
    @Test
    fun baseline_advancesOnEveryAdoption() {
        val local = group(
            members = listOf(
                member("a", todayCount = 5L, lifetime = 5L, weekly = 5L),
                member("b", todayCount = 1L, lifetime = 1L, weekly = 1L)
            )
        )
        GroupRepository.upsertGroupLocally(context, local)
        // Same counted values for a (local == remote), newer
        // adopted row for b.
        val remote = group(
            members = listOf(
                member("a", todayCount = 5L, lifetime = 5L, weekly = 5L, updatedAt = 200L),
                member("b", todayCount = 9L, lifetime = 9L, weekly = 9L, updatedAt = 200L)
            )
        )
        GroupRepository.upsertRemoteGroupLocally(context, remote)
        assertEquals(
            5L,
            GroupRepository.readLastSyncedMemberForTest(context, "grp_r10b", "a")
                ?.lifetimeTotalCount
        )
        assertEquals(
            9L,
            GroupRepository.readLastSyncedMemberForTest(context, "grp_r10b", "b")
                ?.lifetimeTotalCount
        )
    }

    // P2-6: reduce larger than today moves one consistent
    // amount across today/week/ledger/lifetime.
    @Test
    fun reduce_clampedConsistently() = runBlocking {
        assertEquals(
            -5L,
            GroupRepository.cappedGroupCountDelta(
                -50L, listOf(5L, 5L, 5L), lifetimeTotalCount = 100L
            )
        )
        assertEquals(
            0L,
            GroupRepository.cappedGroupCountDelta(
                -50L, listOf(0L, 5L, 0L), lifetimeTotalCount = 100L
            )
        )
        // Lifetime never bounds an add.
        assertEquals(
            10L,
            GroupRepository.cappedGroupCountDelta(
                10L, listOf(0L, 0L), lifetimeTotalCount = 200_000_000L
            )
        )

        GroupRepository.upsertGroupLocally(context, group())
        GroupRepository.adjustMainGroupCount(
            context, "a", "a", "grp_r10b", 5L, todayDateKey = todayKey
        ).getOrThrow()
        // Round 12 Area B P3-5: a partial reduction is REPORTED
        // as a failure carrying the applied delta + updated
        // group, never a silent full success. The clamped part
        // (-5 of -50) is persisted.
        val reduceResult = GroupRepository.adjustMainGroupCount(
            context, "a", "a", "grp_r10b", -50L, todayDateKey = todayKey
        )
        assertTrue(reduceResult.isFailure)
        val partial = reduceResult.exceptionOrNull()
            as GroupRepository.PartialGroupCountException
        assertEquals(-5L, partial.appliedDelta)
        assertEquals(-50L, partial.requestedDelta)
        val reduced = partial.group
        val row = reduced.members.first()
        assertEquals(0L, row.todayCount)
        assertEquals(0L, row.weeklyCount)
        assertEquals(0L, row.lifetimeTotalCount)
        assertTrue(
            GroupRepository.readGroupDailyLedgerForGroup(
                context, "grp_r10b", "a"
            ).isEmpty()
        )
        // Nothing left to reduce today: clear failure.
        assertTrue(
            GroupRepository.adjustMainGroupCount(
                context, "a", "a", "grp_r10b", -1L, todayDateKey = todayKey
            ).isFailure
        )
    }

    // P3-14: the week comes from the caller's date.
    @Test
    fun adjust_weekFromCallerDate() = runBlocking {
        val pastMonday = LocalDate.of(2025, 1, 6)
        assertEquals(
            GroupLogic.currentIsoWeekKey(pastMonday),
            GroupRepository.weekKeyForDateKey(pastMonday.toString())
        )
        GroupRepository.upsertGroupLocally(context, group())
        val adjusted = GroupRepository.adjustMainGroupCount(
            context, "a", "a", "grp_r10b", 3L,
            todayDateKey = pastMonday.toString()
        ).getOrThrow()
        assertEquals(
            GroupLogic.currentIsoWeekKey(pastMonday),
            adjusted.members.first().weeklyDateKey
        )
        assertEquals(3L, adjusted.members.first().weeklyCount)
    }

    // P3-15: future days drop in sanitize and the plain
    // future-day bound alike.
    @Test
    fun futureDays_dropped() {
        val futureKey = today.plusDays(1).toString()
        val days = mapOf(todayKey to 5L, futureKey to 106L, "garbage" to 7L)
        assertEquals(mapOf(todayKey to 5L), dropFutureGroupDays(days, today))
        val row = member(todayCount = 5L, lifetime = 500L, weekly = 500L)
        assertEquals(
            mapOf(todayKey to 5L),
            sanitizeGroupMemberDays(days, row, today)
        )
        val synthesized = row.copy(statsRowSynthesized = true)
        assertEquals(
            mapOf(todayKey to 5L),
            sanitizeGroupMemberDays(days, synthesized, today)
        )
    }

    // P3-13: join segment case-insensitive in the app.
    @Test
    fun inviteLink_joinCaseInsensitive() {
        val host = "https://gen-lang-client-0318050933.firebaseapp.com"
        assertEquals("ABC234", InviteLink.extractCodeFromUri("$host/JOIN/ABC234"))
        assertEquals("ABC234", InviteLink.extractCodeFromUri("$host/Join/abc234"))
        assertEquals(
            "ABC234",
            InviteLink.extractCodeFromUri("$host/JOIN?code=ABC234")
        )
        assertEquals(
            "ABC234",
            InviteLink.extractCodeFromUri("onecrore://JOIN/ABC234")
        )
        assertNull(InviteLink.extractCodeFromUri("$host/JOINX/ABC234"))
    }

    // P3-16: with no WEEK target in force, a closed week's
    // snapshot advances instead of judging late when a
    // target is re-added.
    @Test
    fun weekSnapshot_expiresWithoutTarget() {
        val oldWeek = GroupLogic.currentIsoWeekKey(today.minusWeeks(3))
        GroupCelebrationStore.writeWeekSnapshot(
            context, "a", "grp_r10b", oldWeek, 999_999L,
            System.currentTimeMillis()
        )
        val notice = GroupCelebrationStore.getNextUnseenCelebration(
            context, "a",
            listOf(group(weeklyTarget = null)),
            today = today
        )
        assertNull(notice)
        assertEquals(
            weekKey,
            GroupCelebrationStore.readWeekSnapshot(context, "a", "grp_r10b")?.first
        )

        // Same for a non-WEEK target.
        GroupCelebrationStore.writeWeekSnapshot(
            context, "a", "grp_r10b", oldWeek, 999_999L,
            System.currentTimeMillis()
        )
        GroupCelebrationStore.getNextUnseenCelebration(
            context, "a",
            listOf(
                group(
                    weeklyTarget = 100L,
                    periodKind = GroupPeriodKind.MONTH
                )
            ),
            today = today
        )
        assertEquals(
            weekKey,
            GroupCelebrationStore.readWeekSnapshot(context, "a", "grp_r10b")?.first
        )
    }
}
