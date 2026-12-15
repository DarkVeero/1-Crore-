package com.example

import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.groups.healedCreatorUserId
import com.example.groups.mergeMemberHistoryDaysForPush
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Round 3 Area B (groups/invite) regression tests — pure logic
 * seams for the P1/P2/P3 fixes. Rules arms, cloud transactions
 * and worker/UI paths are covered by trace review; these pin the
 * decision logic the client and rules must agree on.
 */
class GroupRound3AreaBTest {

    private fun member(
        userId: String,
        lifetime: Long = 0L,
        today: Long = 0L,
        weekly: Long = 0L,
        updatedAtMillis: Long = 1L
    ) = GroupMemberProgress(
        userId = userId,
        displayName = userId,
        todayCount = today,
        todayDateKey = "2026-12-15",
        lifetimeTotalCount = lifetime,
        weeklyCount = weekly,
        weeklyDateKey = GroupLogic.currentIsoWeekKey(LocalDate.of(2026, 12, 15)),
        updatedAtMillis = updatedAtMillis
    )

    private fun group(
        members: List<GroupMemberProgress>,
        creator: String = members.first().userId,
        owners: List<String> = listOf(creator),
        serverTotal: Long? = null,
        updatedAtMillis: Long = 100L
    ) = GroupItem(
        id = "grp_test",
        name = "Halqa",
        inviteCode = "ABC234",
        type = GroupType.MAIN_DUROOD,
        creatorUserId = creator,
        ownerUserIds = owners,
        members = members,
        serverTotalCount = serverTotal,
        createdAtMillis = 1_700_000_000_000L,
        updatedAtMillis = updatedAtMillis
    )

    // P1-1: ownerless heal installs ONLY the earliest member —
    // a demoted creator still in the group does not reclaim
    // ownership ahead of them (client and rules formula agree).
    @Test
    fun effectiveOwners_ownerlessHealEarliestOnly() {
        val g = group(
            members = listOf(member("a"), member("b")),
            creator = "b",
            owners = listOf("gone")
        )
        assertEquals(listOf("a"), g.effectiveOwnerUserIds())
    }

    // P1-1: creator heal is earliest-only too.
    @Test
    fun healedCreator_earliestOnly() {
        val g = group(
            members = listOf(member("a"), member("b")),
            creator = "gone",
            owners = listOf("b")
        )
        assertEquals("a", healedCreatorUserId(g))
        // A creator still in the group is never replaced.
        assertEquals("b", healedCreatorUserId(g.copy(creatorUserId = "b")))
    }

    // P2-11: the stored serverTotalCount is never trusted — the
    // total is always the members[] sum.
    @Test
    fun effectiveGroupTotal_recomputedFromMembers() {
        val inflated = group(
            members = listOf(member("a", lifetime = 10L), member("b", lifetime = 5L)),
            serverTotal = 10_000_000L
        )
        assertEquals(15L, inflated.effectiveGroupTotal)
        val deflated = inflated.copy(serverTotalCount = 0L)
        assertEquals(15L, deflated.effectiveGroupTotal)
        // The Firestore map writes the recomputed sum too.
        val map = GroupRepository.groupFirestoreMapForTest(inflated)
        assertEquals(15L, map["serverTotalCount"])
    }

    // P3-16: a local-newer merge must not resurrect a member the
    // cloud removed; only an owed pending join survives.
    @Test
    fun merge_localNewerDoesNotResurrectRemovedMember() {
        val local = group(
            members = listOf(member("a"), member("removed")),
            updatedAtMillis = 300L
        )
        val remote = group(
            members = listOf(member("a")),
            updatedAtMillis = 200L
        )
        val merged = GroupRepository.mergeRemoteAndLocalGroup(local, remote)
        assertEquals(listOf("a"), merged.members.map { it.userId })

        // The same local-only member WITH their own pending join
        // owed is preserved until the join lands.
        val preserved = GroupRepository.mergeRemoteAndLocalGroup(
            local, remote,
            preserveLocalOnlyMemberIds = setOf("removed")
        )
        assertEquals(listOf("a", "removed"), preserved.members.map { it.userId })

        // Another user's pending join preserves nobody (P2-4).
        val otherUsersJoin = GroupRepository.mergeRemoteAndLocalGroup(
            local, remote,
            preserveLocalOnlyMemberIds = setOf("someoneElse")
        )
        assertEquals(listOf("a"), otherUsersJoin.members.map { it.userId })
    }

    // P2-6: after a server-confirmed refresh proves the doc excess
    // is leak, the mirror push caps to the refreshed aggregates
    // exactly and self-cleans; unconfirmed, legit doc days survive.
    @Test
    fun mirrorPush_confirmedExcessSelfCleans() {
        val today = LocalDate.of(2026, 12, 15)
        val self = member("me", lifetime = 0L, today = 0L, weekly = 0L)
        val docDays = mapOf("2026-12-15" to 106L)
        val confirmed = mergeMemberHistoryDaysForPush(
            existingDocDays = docDays,
            ledgerDays = emptyMap(),
            groupCreatedAtMillis = 0L,
            member = self,
            today = today,
            aggregatesConfirmed = true
        )
        assertNull(confirmed["2026-12-15"])

        val unconfirmed = mergeMemberHistoryDaysForPush(
            existingDocDays = docDays,
            ledgerDays = emptyMap(),
            groupCreatedAtMillis = 0L,
            member = self,
            today = today,
            aggregatesConfirmed = false
        )
        assertEquals(106L, unconfirmed["2026-12-15"])
    }

    // P2-6: confirmed cap is the refreshed lifetime — real days up
    // to it survive, the excess above it goes.
    @Test
    fun mirrorPush_confirmedCapKeepsRealDays() {
        val today = LocalDate.of(2026, 12, 15)
        val self = member("me", lifetime = 10L, today = 10L, weekly = 10L)
        val merged = mergeMemberHistoryDaysForPush(
            existingDocDays = mapOf("2026-12-15" to 106L),
            ledgerDays = mapOf("2026-12-15" to 10L),
            groupCreatedAtMillis = 0L,
            member = self,
            today = today,
            aggregatesConfirmed = true
        )
        assertEquals(10L, merged["2026-12-15"])
    }

    // P1-3: rename/target success merges the actor's local member
    // row (unpushed taps) over the cloud-base outcome.
    @Test
    fun withLocalMemberRow_preservesUnpushedTaps() {
        val outcome = group(
            members = listOf(
                member("me", lifetime = 100L, updatedAtMillis = 100L),
                member("b", lifetime = 5L)
            ),
            serverTotal = 105L,
            updatedAtMillis = 200L
        )
        val local = group(
            members = listOf(
                member("me", lifetime = 130L, updatedAtMillis = 150L),
                member("b", lifetime = 5L)
            ),
            updatedAtMillis = 150L
        )
        val merged = GroupRepository.withLocalMemberRow(
            outcome, local, userId = "me", preserveLocalRow = false
        )
        assertEquals(
            130L,
            merged.members.first { it.userId == "me" }.lifetimeTotalCount
        )
        assertEquals(135L, merged.effectiveGroupTotal)

        // Dirty row wins even when its stamp is not newer.
        val dirtyLocal = group(
            members = listOf(
                member("me", lifetime = 130L, updatedAtMillis = 50L),
                member("b", lifetime = 5L)
            )
        )
        val dirtyMerged = GroupRepository.withLocalMemberRow(
            outcome, dirtyLocal, userId = "me", preserveLocalRow = true
        )
        assertEquals(
            130L,
            dirtyMerged.members.first { it.userId == "me" }.lifetimeTotalCount
        )

        // A synced local row never rolls the outcome back.
        val syncedLocal = group(
            members = listOf(
                member("me", lifetime = 90L, updatedAtMillis = 50L),
                member("b", lifetime = 5L)
            )
        )
        val untouched = GroupRepository.withLocalMemberRow(
            outcome, syncedLocal, userId = "me", preserveLocalRow = false
        )
        assertEquals(
            100L,
            untouched.members.first { it.userId == "me" }.lifetimeTotalCount
        )
    }
}
