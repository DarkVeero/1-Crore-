package com.example

import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupPeriodKind
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.groups.filterDaysFromGroupAndJoin
import com.example.groups.healedCreatorUserId
import com.example.groups.mergeMemberHistoryDaysForPush
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 2 Area B (groups/invite) regression tests — pure logic seams
 * for the P1/P2/P3 fixes. Cloud-transaction, mutex and UI paths are
 * covered by trace review; these pin the decision logic.
 */
class GroupRound2AreaBTest {

    private fun member(
        userId: String,
        lifetime: Long = 0L,
        today: Long = 0L,
        weekly: Long = 0L,
        joinedAtMillis: Long = 0L
    ) = GroupMemberProgress(
        userId = userId,
        displayName = userId,
        todayCount = today,
        todayDateKey = "2026-12-15",
        lifetimeTotalCount = lifetime,
        weeklyCount = weekly,
        weeklyDateKey = GroupLogic.currentIsoWeekKey(LocalDate.of(2026, 12, 15)),
        updatedAtMillis = 1L,
        joinedAtMillis = joinedAtMillis
    )

    private fun group(
        members: List<GroupMemberProgress>,
        creator: String = members.first().userId,
        owners: List<String> = listOf(creator),
        type: GroupType = GroupType.MAIN_DUROOD,
        weeklyTarget: Long? = null,
        periodKind: GroupPeriodKind = GroupPeriodKind.WEEK,
        startKey: String = "",
        endKey: String = ""
    ) = GroupItem(
        id = "grp_test",
        name = "Halqa",
        inviteCode = "ABC234",
        type = type,
        creatorUserId = creator,
        ownerUserIds = owners,
        members = members,
        serverTotalCount = members.sumOf { it.lifetimeTotalCount },
        createdAtMillis = 1_700_000_000_000L,
        updatedAtMillis = 100L,
        weeklyTargetCount = weeklyTarget,
        targetPeriodKind = periodKind,
        targetPeriodStartDateKey = startKey,
        targetPeriodEndDateKey = endKey
    )

    private fun millisOf(date: LocalDate): Long =
        date.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

    // P1-1: stale local aggregates must not trim legit doc days on
    // the mirror push (cap = max(local, doc-implied)).
    @Test
    fun mirrorPush_staleLocalAggregatesDoNotTrimDocDays() {
        val today = LocalDate.of(2026, 12, 15)
        // Local row knows only 5 lifetime; the doc holds 30 legit
        // days from another device.
        val staleSelf = member("me", lifetime = 5L, today = 5L, weekly = 5L)
        val merged = mergeMemberHistoryDaysForPush(
            existingDocDays = mapOf("2026-12-14" to 10L, "2026-12-15" to 20L),
            ledgerDays = mapOf("2026-12-15" to 5L),
            groupCreatedAtMillis = 0L,
            member = staleSelf,
            today = today
        )
        // Yesterday's doc day survives. Round 13 P2: today's
        // day merges MAX — the stale ledger (5) no longer
        // overwrites the newer cloud day (20); only an
        // explicit-reduce marker may decrease a cloud day.
        assertEquals(10L, merged["2026-12-14"])
        assertEquals(20L, merged["2026-12-15"])
    }

    // P1-1: pre-join doc days are still filtered on push.
    @Test
    fun mirrorPush_preJoinDocDaysFiltered() {
        val today = LocalDate.of(2026, 12, 15)
        val self = member(
            "me", lifetime = 100L, weekly = 100L,
            joinedAtMillis = millisOf(LocalDate.of(2026, 12, 14))
        )
        val merged = mergeMemberHistoryDaysForPush(
            existingDocDays = mapOf("2026-12-10" to 50L, "2026-12-14" to 10L),
            ledgerDays = emptyMap(),
            groupCreatedAtMillis = millisOf(LocalDate.of(2026, 12, 1)),
            member = self,
            today = today
        )
        assertNull(merged["2026-12-10"])
        assertEquals(10L, merged["2026-12-14"])
    }

    // P1-4: departed owners heal everywhere; effective owners are
    // always a subset of members.
    @Test
    fun effectiveOwners_departedOwnersHealed() {
        val g = group(
            members = listOf(member("a"), member("b")),
            creator = "a",
            owners = listOf("a", "gone", "b")
        )
        assertEquals(listOf("a", "b"), g.effectiveOwnerUserIds())
        assertTrue(g.effectiveOwnerUserIds().all { owner -> g.members.any { it.userId == owner } })
    }

    @Test
    fun effectiveOwners_allDepartedFallsBackToCreatorThenEarliest() {
        // Round 3 Area B P1-1 supersedes the creator preference:
        // the ownerless heal installs ONLY the earliest member
        // (rules formula), even when the creator is still a member.
        val creatorStillMember = group(
            members = listOf(member("a"), member("b")),
            creator = "b",
            owners = listOf("gone")
        )
        assertEquals(listOf("a"), creatorStillMember.effectiveOwnerUserIds())

        val creatorGone = group(
            members = listOf(member("a"), member("b")),
            creator = "gone",
            owners = listOf("gone", "alsoGone")
        )
        assertEquals(listOf("a"), creatorGone.effectiveOwnerUserIds())
        assertEquals("a", healedCreatorUserId(creatorGone))
    }

    // P1-4: the Firestore map writes the healed creator + owners.
    @Test
    fun firestoreMap_writesHealedCreatorAndOwners() {
        val g = group(
            members = listOf(member("a"), member("b")),
            creator = "gone",
            owners = listOf("gone", "b")
        )
        val map = GroupRepository.groupFirestoreMapForTest(g)
        assertEquals("a", map["creatorUserId"])
        assertEquals(listOf("b"), map["ownerUserIds"])
    }

    // P1-4: merge heals owners against merged members (a
    // pending-removed owner must not survive the merge).
    @Test
    fun merge_ownersHealedAgainstMergedMembers() {
        val local = group(
            members = listOf(member("a"), member("b")),
            creator = "a",
            owners = listOf("a", "b")
        )
        val remote = group(
            members = listOf(member("a"), member("b")),
            creator = "a",
            owners = listOf("a", "b")
        ).copy(updatedAtMillis = 200L)
        val merged = GroupRepository.mergeRemoteAndLocalGroup(
            local, remote, pendingRemovedUserIds = setOf("b")
        )
        assertEquals(listOf("a"), merged.members.map { it.userId })
        assertEquals(listOf("a"), merged.effectiveOwnerUserIds())
    }

    // P2-10: display filter drops pre-join days, keeps join day.
    @Test
    fun filterDaysFromGroupAndJoin_dropsPreJoinDays() {
        val days = mapOf(
            "2026-12-01" to 5L,
            "2026-12-10" to 7L,
            "2026-12-14" to 9L,
            "2026-12-15" to 11L
        )
        val filtered = filterDaysFromGroupAndJoin(
            days,
            groupCreatedAtMillis = millisOf(LocalDate.of(2026, 12, 1)),
            memberJoinedAtMillis = millisOf(LocalDate.of(2026, 12, 14))
        )
        assertEquals(mapOf("2026-12-14" to 9L, "2026-12-15" to 11L), filtered)
    }

    @Test
    fun filterDaysFromGroupAndJoin_unknownJoinFallsBackToCreation() {
        val days = mapOf("2026-11-30" to 5L, "2026-12-01" to 7L)
        val filtered = filterDaysFromGroupAndJoin(
            days,
            groupCreatedAtMillis = millisOf(LocalDate.of(2026, 12, 1)),
            memberJoinedAtMillis = 0L
        )
        assertEquals(mapOf("2026-12-01" to 7L), filtered)
    }

    // P2-14: max-5 counting set — cloud membership + local pending
    // create/join; pending delete/leave and stale local copies do
    // not block a slot; the target group is excluded.
    @Test
    fun countingTowardLimit_cloudPlusPendingExcludesStaleAndDeleting() {
        val counting = GroupLogic.groupIdsCountingTowardLimit(
            localMemberGroupIds = setOf("g1", "g2", "stale", "deleting", "leaving"),
            cloudGroupIds = setOf("g1", "g2", "g3"),
            pendingCreateOrJoinGroupIds = setOf("creating", "deleting"),
            pendingDeleteGroupIds = setOf("deleting"),
            pendingLeaveGroupIds = setOf("leaving"),
            excludeGroupId = "creating"
        )
        assertEquals(setOf("g1", "g2", "g3"), counting)
    }

    @Test
    fun countingTowardLimit_withoutCloudUsesLocalMemberships() {
        val counting = GroupLogic.groupIdsCountingTowardLimit(
            localMemberGroupIds = setOf("g1", "g2", "deleting"),
            cloudGroupIds = null,
            pendingCreateOrJoinGroupIds = emptySet(),
            pendingDeleteGroupIds = setOf("deleting"),
            pendingLeaveGroupIds = emptySet()
        )
        assertEquals(setOf("g1", "g2"), counting)
    }

    // P2-15: MONTH/CUSTOM completion notice from period histories;
    // WEEK never judged here; below target is silent.
    @Test
    fun periodTargetCompleteNotice_monthComplete() {
        val g = group(
            members = listOf(member("a")),
            weeklyTarget = 1000L,
            periodKind = GroupPeriodKind.MONTH
        )
        val notice = GroupLogic.periodTargetCompleteNotice(
            g, periodTotal = 1000L, today = LocalDate.of(2026, 12, 15), nowMillis = 42L
        )
        assertNotNull(notice)
        assertEquals("grp_test_period_target_monthly_2026-12_complete", notice!!.id)
        assertTrue(notice.message.contains("monthly target"))
        assertNull(
            GroupLogic.periodTargetCompleteNotice(
                g, periodTotal = 999L, today = LocalDate.of(2026, 12, 15)
            )
        )
    }

    @Test
    fun periodTargetCompleteNotice_customAndWeek() {
        val custom = group(
            members = listOf(member("a")),
            weeklyTarget = 500L,
            periodKind = GroupPeriodKind.CUSTOM,
            startKey = "2026-12-01",
            endKey = "2026-12-31"
        )
        val notice = GroupLogic.periodTargetCompleteNotice(
            custom, periodTotal = 750L, today = LocalDate.of(2026, 12, 15)
        )
        assertNotNull(notice)
        assertTrue(notice!!.message.contains("custom target"))

        val week = group(
            members = listOf(member("a")),
            weeklyTarget = 500L,
            periodKind = GroupPeriodKind.WEEK
        )
        assertNull(
            GroupLogic.periodTargetCompleteNotice(
                week, periodTotal = 750L, today = LocalDate.of(2026, 12, 15)
            )
        )
    }

    // P3-20: denied pending ops back off; transient failures do not.
    @Test
    fun pendingOpBackoff_deniedOnly() {
        assertTrue(GroupRepository.pendingOpBackoffMillis(denied = true) > 0L)
        assertEquals(0L, GroupRepository.pendingOpBackoffMillis(denied = false))
    }
}
