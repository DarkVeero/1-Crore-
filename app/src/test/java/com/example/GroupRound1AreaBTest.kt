package com.example

import com.example.groups.GroupItem
import com.example.groups.GroupJoinException
import com.example.groups.GroupJoinFailureKind
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupPeriodKind
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.groups.healedCreatorUserId
import com.example.groups.memberPeriodCountForDisplay
import com.example.groups.mergeMemberHistoryDaysForPush
import com.example.groups.resolveOwnersAndCreatorAfterRemoval
import com.example.groups.shouldClearPendingInvite
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 1 Area B (groups/invite) regression tests — pure logic seams
 * for the P1/P2/P3 fixes. Cloud-transaction paths are covered by the
 * Robolectric suite where feasible; these pin the decision logic.
 */
class GroupRound1AreaBTest {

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
        updatedAtMillis: Long = 100L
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
        updatedAtMillis = updatedAtMillis,
        weeklyTargetCount = weeklyTarget,
        targetPeriodKind = periodKind
    )

    // P1-1: sign-out / second device — empty ledger must never wipe
    // the existing member_history doc days.
    @Test
    fun mirrorPush_emptyLedgerPreservesExistingDocDays() {
        val today = LocalDate.of(2026, 12, 15)
        val self = member("me", lifetime = 30L, weekly = 30L)
        val merged = mergeMemberHistoryDaysForPush(
            existingDocDays = mapOf("2026-12-14" to 10L, "2026-12-15" to 20L),
            ledgerDays = emptyMap(),
            groupCreatedAtMillis = 0L,
            member = self,
            today = today
        )
        assertEquals(mapOf("2026-12-14" to 10L, "2026-12-15" to 20L), merged)
    }

    // P1-1 + P2-9: ledger wins per-day (reductions land), days before
    // group creation / join are dropped so a polluted doc cleans.
    @Test
    fun mirrorPush_ledgerWinsAndPreJoinDaysDrop() {
        val today = LocalDate.of(2026, 12, 15)
        val joinedAt = LocalDate.of(2026, 12, 14)
            .atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val self = member("me", lifetime = 25L, weekly = 25L, joinedAtMillis = joinedAt)
        val merged = mergeMemberHistoryDaysForPush(
            existingDocDays = mapOf(
                "2026-12-10" to 106L, // leaked personal, pre-join
                "2026-12-14" to 20L,
                "2026-12-15" to 5L
            ),
            ledgerDays = mapOf("2026-12-15" to 5L, "2026-12-14" to 20L),
            groupCreatedAtMillis = 0L,
            member = self,
            today = today
        )
        assertEquals(mapOf("2026-12-14" to 20L, "2026-12-15" to 5L), merged)
    }

    // P1-3: demoted creator (not an owner) leaves — creator transfers
    // even though other owners remain.
    @Test
    fun creatorTransfer_demotedCreatorLeaves() {
        val remaining = listOf(member("owner2"), member("plain"))
        val (owners, creator) = resolveOwnersAndCreatorAfterRemoval(
            remainingMembers = remaining,
            currentOwners = listOf("owner2"),
            currentCreatorUserId = "creator",
            removedUserId = "creator"
        )
        assertEquals(listOf("owner2"), owners)
        assertEquals("owner2", creator)
    }

    @Test
    fun creatorTransfer_creatorOwnerLeavesOthersRemain() {
        val remaining = listOf(member("owner2"), member("plain"))
        val (owners, creator) = resolveOwnersAndCreatorAfterRemoval(
            remainingMembers = remaining,
            currentOwners = listOf("creator", "owner2"),
            currentCreatorUserId = "creator",
            removedUserId = "creator"
        )
        assertEquals(listOf("owner2"), owners)
        assertEquals("owner2", creator)
    }

    @Test
    fun creatorTransfer_plainMemberLeavesNothingChanges() {
        val remaining = listOf(member("creator"), member("owner2"))
        val (owners, creator) = resolveOwnersAndCreatorAfterRemoval(
            remainingMembers = remaining,
            currentOwners = listOf("creator", "owner2"),
            currentCreatorUserId = "creator",
            removedUserId = "plain"
        )
        assertEquals(listOf("creator", "owner2"), owners)
        assertEquals("creator", creator)
    }

    @Test
    fun creatorTransfer_lastOwnerLeavesEarliestBecomesOwnerAndCreator() {
        val remaining = listOf(member("plain1"), member("plain2"))
        val (owners, creator) = resolveOwnersAndCreatorAfterRemoval(
            remainingMembers = remaining,
            currentOwners = listOf("creator"),
            currentCreatorUserId = "creator",
            removedUserId = "creator"
        )
        assertEquals(listOf("plain1"), owners)
        assertEquals("plain1", creator)
    }

    @Test
    fun healedCreator_legacyDepartedCreator() {
        val g = group(listOf(member("a"), member("b")), creator = "gone", owners = listOf("a"))
        assertEquals("a", healedCreatorUserId(g))
        val ok = group(listOf(member("a"), member("b")), creator = "b", owners = listOf("a"))
        assertEquals("b", healedCreatorUserId(ok))
    }

    // P2-6: custom-zikr ranking shows weekly, not 0; failed history
    // load falls back for WEEK, shows nothing for MONTH.
    @Test
    fun periodCount_customZikrShowsWeekly() {
        assertEquals(
            42L,
            memberPeriodCountForDisplay(
                GroupType.CUSTOM_ZIKR, GroupPeriodKind.WEEK,
                historiesLoading = false, hasHistory = false,
                periodCount = 0L, instantWeeklyCount = 42L
            )
        )
    }

    @Test
    fun periodCount_failedLoadFallback() {
        assertEquals(
            7L,
            memberPeriodCountForDisplay(
                GroupType.MAIN_DUROOD, GroupPeriodKind.WEEK,
                historiesLoading = false, hasHistory = false,
                periodCount = 0L, instantWeeklyCount = 7L
            )
        )
        assertNull(
            memberPeriodCountForDisplay(
                GroupType.MAIN_DUROOD, GroupPeriodKind.MONTH,
                historiesLoading = false, hasHistory = false,
                periodCount = 0L, instantWeeklyCount = 7L
            )
        )
        assertEquals(
            9L,
            memberPeriodCountForDisplay(
                GroupType.MAIN_DUROOD, GroupPeriodKind.MONTH,
                historiesLoading = false, hasHistory = true,
                periodCount = 9L, instantWeeklyCount = 7L
            )
        )
    }

    // P2-11: celebrations judge by period kind.
    @Test
    fun celebrations_monthlyTargetNotJudgedWeekly() {
        val today = LocalDate.of(2026, 12, 15)
        val members = listOf(member("a", lifetime = 500L, weekly = 500L))
        val monthly = group(members, weeklyTarget = 100L, periodKind = GroupPeriodKind.MONTH)
        assertTrue(
            GroupLogic.computeCelebrations(monthly, "a", today)
                .none { it.type.name.contains("WEEKLY_TARGET") }
        )
        assertNull(GroupLogic.weeklyTargetRolloverNotice(monthly, "2026-W50", 500L))
        val weekly = group(members, weeklyTarget = 100L, periodKind = GroupPeriodKind.WEEK)
        assertTrue(
            GroupLogic.computeCelebrations(weekly, "a", today)
                .any { it.type.name.contains("WEEKLY_TARGET") }
        )
    }

    // P1-5: full pasted link / share message extracts the code.
    @Test
    fun extractInvite_fullLinkAndShareMessage() {
        assertEquals(
            "GV2HH8",
            GroupLogic.extractInviteCodeInput(
                "https://gen-lang-client-0318050933.firebaseapp.com/join/GV2HH8"
            )
        )
        assertEquals(
            "GV2HH8",
            GroupLogic.extractInviteCodeInput(
                "Halqa\nJoin: https://gen-lang-client-0318050933.firebaseapp.com/join/GV2HH8\nInvite Code: GV2HH8"
            )
        )
        // Trailing words after the labelled code are not eaten.
        assertEquals(
            "GV2HH8",
            GroupLogic.extractInviteCodeInput("Invite Code: GV2HH8 join us today please")
        )
    }

    // P2-12: permanent denial clears a pending invite; transient and
    // group-limit keep it.
    @Test
    fun pendingInvite_permanentClearsTransientKeeps() {
        assertTrue(shouldClearPendingInvite(null))
        assertTrue(
            shouldClearPendingInvite(
                GroupJoinException(GroupJoinFailureKind.PERMANENT, "denied")
            )
        )
        assertTrue(
            shouldClearPendingInvite(
                GroupJoinException(GroupJoinFailureKind.INVALID_CODE, "bad")
            )
        )
        assertFalse(
            shouldClearPendingInvite(
                GroupJoinException(GroupJoinFailureKind.TRANSIENT, "offline")
            )
        )
        assertFalse(
            shouldClearPendingInvite(
                GroupJoinException(GroupJoinFailureKind.GROUP_LIMIT, "full")
            )
        )
    }

    // P2-11: full-set map preserves a non-default period by default,
    // omits WEEK, explicit false omits (pre-deploy fallback).
    @Test
    fun firestoreMap_periodPreservation() {
        val monthly = group(
            listOf(member("a")), weeklyTarget = 100L, periodKind = GroupPeriodKind.MONTH
        )
        assertEquals(
            "monthly",
            GroupRepository.groupFirestoreMapForTest(monthly)["targetPeriodKind"]
        )
        assertFalse(
            "targetPeriodKind" in GroupRepository.groupFirestoreMapForTest(
                monthly, includeTargetPeriodKind = false
            )
        )
        val weekly = group(listOf(member("a")), weeklyTarget = 100L)
        assertFalse("targetPeriodKind" in GroupRepository.groupFirestoreMapForTest(weekly))
    }

    // P2-9: joinedAtMillis rides only when known, so legacy member
    // maps stay byte-identical for the rules' one-member diff.
    @Test
    fun firestoreMap_joinedAtOnlyWhenKnown() {
        val g = group(
            listOf(member("a", joinedAtMillis = 123L), member("b"))
        )
        @Suppress("UNCHECKED_CAST")
        val members = GroupRepository.groupFirestoreMapForTest(g)["members"]
            as List<Map<String, Any?>>
        assertEquals(123L, members[0]["joinedAtMillis"])
        assertFalse("joinedAtMillis" in members[1])
        val parsed = GroupRepository.parseFirestoreGroupDocForTest(
            g.id, GroupRepository.groupFirestoreMapForTest(g)
        )
        assertEquals(123L, parsed?.members?.first()?.joinedAtMillis)
        assertEquals(0L, parsed?.members?.get(1)?.joinedAtMillis)
    }

    // P2-11 merge: pending period/target survive a remote-newer merge;
    // a departed creator heals in the merge.
    @Test
    fun merge_preservesPendingPeriodAndHealsCreator() {
        val local = group(
            listOf(member("a"), member("b")),
            creator = "a", owners = listOf("a"),
            weeklyTarget = 999L, periodKind = GroupPeriodKind.MONTH,
            updatedAtMillis = 100L
        )
        val remote = group(
            listOf(member("a"), member("b")),
            creator = "gone", owners = listOf("a"),
            weeklyTarget = 100L, periodKind = GroupPeriodKind.WEEK,
            updatedAtMillis = 200L
        )
        val merged = GroupRepository.mergeRemoteAndLocalGroup(
            local, remote,
            preserveLocalWeeklyTarget = true,
            preserveLocalTargetPeriod = true
        )
        assertEquals(999L, merged.weeklyTargetCount)
        assertEquals(GroupPeriodKind.MONTH, merged.targetPeriodKind)
        assertEquals("a", merged.creatorUserId)
    }
}
