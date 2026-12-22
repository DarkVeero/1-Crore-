package com.example

import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.groups.PendingInvitePeekDecision
import com.example.groups.PendingInviteStore
import com.example.groups.mergeMemberHistoryDaysForPush
import com.example.groups.pendingInvitePeekDecision
import com.example.groups.shouldClearPendingInviteForAccount
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 5 Area B (groups/invite) regression tests — pure logic
 * seams for the P1/P2/P3 fixes. Rules arms (relative memberIds
 * order on every arm, duplicate-earliest leave/remove),
 * cloud transactions and worker/UI paths are covered by trace
 * review; these pin the decision logic the client and rules
 * must agree on.
 */
class GroupRound5AreaBTest {

    private fun member(
        userId: String,
        lifetime: Long = 0L,
        today: Long = 0L,
        weekly: Long = 0L,
        updatedAtMillis: Long = 1L,
        joinedAtMillis: Long = 0L,
        synthesized: Boolean = false
    ) = GroupMemberProgress(
        userId = userId,
        displayName = userId,
        todayCount = today,
        todayDateKey = "2026-12-15",
        lifetimeTotalCount = lifetime,
        weeklyCount = weekly,
        weeklyDateKey = GroupLogic.currentIsoWeekKey(LocalDate.of(2026, 12, 15)),
        updatedAtMillis = updatedAtMillis,
        joinedAtMillis = joinedAtMillis,
        statsRowSynthesized = synthesized
    )

    private fun group(
        members: List<GroupMemberProgress>,
        creator: String = members.first().userId,
        owners: List<String> = listOf(creator),
        updatedAtMillis: Long = 100L
    ) = GroupItem(
        id = "grp_test",
        name = "Halqa",
        inviteCode = "ABC234",
        type = GroupType.MAIN_DUROOD,
        creatorUserId = creator,
        ownerUserIds = owners,
        members = members,
        serverTotalCount = null,
        createdAtMillis = 1_700_000_000_000L,
        updatedAtMillis = updatedAtMillis
    )

    private fun memberMap(
        uid: String,
        lifetime: Long,
        updatedAtMillis: Long = 1L
    ) = mapOf<String, Any?>(
        "userId" to uid,
        "displayName" to uid,
        "todayCount" to 0L,
        "todayDateKey" to "2026-12-15",
        "lifetimeTotalCount" to lifetime,
        "weeklyCount" to 0L,
        "weeklyDateKey" to "",
        "updatedAtMillis" to updatedAtMillis
    )

    private fun doc(
        memberIds: List<Any?>,
        members: List<Any?>,
        overrides: Map<String, Any?> = emptyMap()
    ) = mapOf<String, Any?>(
        "name" to "Halqa",
        "inviteCode" to "ABC234",
        "type" to "main_durood",
        "zikrName" to "",
        "targetCount" to 100_000L,
        "creatorUserId" to "a",
        "ownerUserIds" to listOf("a"),
        "memberIds" to memberIds,
        "members" to members,
        "serverTotalCount" to 0L,
        "createdAtMillis" to 1_700_000_000_000L,
        "updatedAtMillis" to 100L
    ) + overrides

    // P1: non-map rows are skipped (the old unchecked cast
    // crashed the parse), non-string ids dropped, and every
    // numeric field is clamped to the rules shape.
    @Test
    fun parse_nonMapRowsSkippedAndValuesClamped() {
        val parsed = GroupRepository.parseFirestoreGroupDocForTest(
            "grp_test",
            doc(
                memberIds = listOf("a", 42, "b", null),
                members = listOf(
                    "not-a-map",
                    memberMap("a", lifetime = -50L, updatedAtMillis = -5L),
                    12345,
                    null,
                    memberMap("b", lifetime = 10L)
                ),
                overrides = mapOf(
                    "name" to "x".repeat(200),
                    "targetCount" to -1L,
                    "weeklyTargetCount" to 999_999_999L,
                    "serverTotalCount" to -9L,
                    "createdAtMillis" to -100L,
                    "updatedAtMillis" to -100L,
                    "ownerUserIds" to listOf("a", "a", "b", "c", "d", "e", "f")
                )
            )
        )!!
        assertEquals(listOf("a", "b"), parsed.members.map { it.userId })
        assertEquals(0L, parsed.members[0].lifetimeTotalCount)
        assertEquals(0L, parsed.members[0].updatedAtMillis)
        assertEquals(10L, parsed.effectiveGroupTotal)
        assertEquals(80, parsed.name.length)
        assertEquals(1L, parsed.targetCount)
        assertEquals(100_000_000L, parsed.weeklyTargetCount)
        assertEquals(0L, parsed.serverTotalCount)
        assertEquals(0L, parsed.createdAtMillis)
        assertEquals(0L, parsed.updatedAtMillis)
        // Round 6 Area B: owners are filtered to
        // actual members BEFORE the cap — ghost
        // owners c..f cannot crowd out or ride
        // along; only member owners a, b stand.
        assertEquals(listOf("a", "b"), parsed.ownerUserIds)
    }

    // P1: a member with no members[] row gets a SYNTHESIZED
    // zero row, and the mirror merge can never confirm
    // aggregates against it — the history doc survives.
    @Test
    fun synthesizedZeroRow_neverWipesHistory() {
        val parsed = GroupRepository.parseFirestoreGroupDocForTest(
            "grp_test",
            doc(
                memberIds = listOf("a", "me"),
                members = listOf(memberMap("a", lifetime = 10L))
            )
        )!!
        val me = parsed.members.first { it.userId == "me" }
        assertTrue(me.statsRowSynthesized)
        assertFalse(parsed.members.first { it.userId == "a" }.statsRowSynthesized)

        val today = LocalDate.of(2026, 12, 15)
        val docDays = mapOf("2026-12-15" to 40L, "2026-12-14" to 60L)
        val pushed = mergeMemberHistoryDaysForPush(
            existingDocDays = docDays,
            ledgerDays = emptyMap(),
            groupCreatedAtMillis = 0L,
            member = me,
            today = today,
            // Even a "server-confirmed" verdict against the
            // synthesized zeros must not cap the doc away.
            aggregatesConfirmed = true
        )
        assertEquals(docDays, pushed)

        // A real zero row (not synthesized) still self-cleans
        // a proven leak when confirmed.
        val cleaned = mergeMemberHistoryDaysForPush(
            existingDocDays = docDays,
            ledgerDays = emptyMap(),
            groupCreatedAtMillis = 0L,
            member = member("me", lifetime = 0L),
            today = today,
            aggregatesConfirmed = true
        )
        assertTrue(cleaned.isEmpty())
    }

    // P3: duplicate rows keep the NEWEST row (a deliberate
    // reduction is not resurrected by the stronger stale
    // duplicate); ties keep the strongest; join date survives.
    @Test
    fun duplicateRows_newestWins() {
        val rows = GroupRepository.reconcileMemberRows(
            memberIds = listOf("a"),
            rows = listOf(
                member("a", lifetime = 500L, updatedAtMillis = 10L, joinedAtMillis = 5L),
                member("a", lifetime = 200L, updatedAtMillis = 20L)
            )
        )
        assertEquals(1, rows.size)
        assertEquals(200L, rows[0].lifetimeTotalCount)
        assertEquals(5L, rows[0].joinedAtMillis)

        val tie = GroupRepository.reconcileMemberRows(
            memberIds = listOf("a"),
            rows = listOf(
                member("a", lifetime = 200L, updatedAtMillis = 20L),
                member("a", lifetime = 500L, updatedAtMillis = 20L)
            )
        )
        assertEquals(500L, tie[0].lifetimeTotalCount)
    }

    // P2: sequential owner changes compose — add b offline,
    // then add c offline: the stored intent is base [a] ->
    // [a, b, c], so the retry merge onto cloud [a] keeps both.
    @Test
    fun composeOwnerIntent_sequentialChanges() {
        val first = GroupRepository.composeOwnerIntent(
            existingIntent = null,
            newBase = listOf("a"),
            newProposed = listOf("a", "b")
        )
        val composed = GroupRepository.composeOwnerIntent(
            existingIntent = first,
            newBase = listOf("a", "b"),
            newProposed = listOf("a", "b", "c")
        )
        assertEquals(listOf("a"), composed.first)
        assertEquals(listOf("a", "b", "c"), composed.second)
        assertEquals(
            listOf("a", "b", "c"),
            GroupRepository.mergeOwnerIntent(
                cloudOwners = listOf("a"),
                intentBase = composed.first,
                intentProposed = composed.second
            )
        )
        // Add then remove the same member composes to a no-op.
        val undone = GroupRepository.composeOwnerIntent(
            existingIntent = first,
            newBase = listOf("a", "b"),
            newProposed = listOf("a")
        )
        assertEquals(listOf("a"), undone.first)
        assertEquals(listOf("a"), undone.second)
        // A concurrent cloud owner survives the composed retry.
        assertEquals(
            listOf("a", "d", "b", "c"),
            GroupRepository.mergeOwnerIntent(
                cloudOwners = listOf("a", "d"),
                intentBase = composed.first,
                intentProposed = composed.second
            )
        )
    }

    // P2: outcome merge keeps pending-join members, drops
    // pending-removed members, heals owner/creator against
    // the merged list, and preserves actor intent fields.
    @Test
    fun mergeOutcome_pendingJoinAndRemoved() {
        val local = group(
            members = listOf(
                member("a", lifetime = 10L),
                member("joiner", lifetime = 3L),
                member("removed", lifetime = 7L)
            ),
            owners = listOf("a"),
            updatedAtMillis = 200L
        ).copy(name = "Pending Name")
        // Cloud-base outcome: joiner not there yet, removed
        // still there (and holding the creator slot).
        val outcome = group(
            members = listOf(
                member("a", lifetime = 10L),
                member("removed", lifetime = 7L)
            ),
            creator = "removed",
            owners = listOf("removed"),
            updatedAtMillis = 300L
        ).copy(name = "Cloud Name")
        val merged = GroupRepository.mergeOutcomeGroup(
            local = local,
            outcome = outcome,
            pendingJoinUserIds = setOf("joiner"),
            pendingRemovedUserIds = setOf("removed"),
            preserveName = true
        )
        assertEquals(listOf("a", "joiner"), merged.members.map { it.userId })
        assertEquals("Pending Name", merged.name)
        // Creator/owners heal to the earliest merged member.
        assertEquals("a", merged.creatorUserId)
        assertEquals(listOf("a"), merged.ownerUserIds)
        assertEquals(13L, merged.effectiveGroupTotal)

        // Without the pending flags the outcome stands as-is.
        val plain = GroupRepository.mergeOutcomeGroup(local, outcome)
        assertEquals(listOf("a", "removed"), plain.members.map { it.userId })
        assertEquals("Cloud Name", plain.name)
    }

    // P3: a group delete takes the union of persisted, cloud
    // and actor history docs — cloud-only members' docs do
    // not orphan.
    @Test
    fun deleteHistory_unionCloudMembers() {
        assertEquals(
            listOf("a", "b", "cloudOnly", "actor"),
            GroupRepository.deleteHistoryUserIds(
                persistedMemberUserIds = listOf("a", "b", "a", ""),
                cloudMemberUserIds = listOf("b", "cloudOnly"),
                actorUserId = "actor"
            )
        )
    }

    // P3: pending invite peek/expiry/clear are account-bound.
    @Test
    fun pendingInvite_accountBoundDecisions() {
        val now = 1_000_000_000L
        val fresh = now - 60_000L
        // Bound code: own account returns, other account and
        // signed-out peeks keep it hidden.
        assertEquals(
            PendingInvitePeekDecision.RETURN,
            pendingInvitePeekDecision(fresh, "a", "a", now)
        )
        assertEquals(
            PendingInvitePeekDecision.KEEP_HIDDEN,
            pendingInvitePeekDecision(fresh, "a", "b", now)
        )
        assertEquals(
            PendingInvitePeekDecision.KEEP_HIDDEN,
            pendingInvitePeekDecision(fresh, "a", "", now)
        )
        // Unbound code: first signed-in peek claims it.
        assertEquals(
            PendingInvitePeekDecision.CLAIM_AND_RETURN,
            pendingInvitePeekDecision(fresh, "", "b", now)
        )
        assertEquals(
            PendingInvitePeekDecision.RETURN,
            pendingInvitePeekDecision(fresh, "", "", now)
        )
        // Expiry: legacy unstamped, past TTL, future stamp.
        assertEquals(
            PendingInvitePeekDecision.DROP_EXPIRED,
            pendingInvitePeekDecision(0L, "a", "a", now)
        )
        assertEquals(
            PendingInvitePeekDecision.DROP_EXPIRED,
            pendingInvitePeekDecision(
                now - PendingInviteStore.PENDING_INVITE_TTL_MILLIS - 1L,
                "a", "a", now
            )
        )
        assertEquals(
            PendingInvitePeekDecision.DROP_EXPIRED,
            pendingInvitePeekDecision(now + 60_000L, "a", "a", now)
        )
        // Clear: only the bound account (or an unbound code).
        assertTrue(shouldClearPendingInviteForAccount("ABC234", "ABC234", "a", "a"))
        assertFalse(shouldClearPendingInviteForAccount("ABC234", "ABC234", "a", "b"))
        assertFalse(shouldClearPendingInviteForAccount("ABC234", "ABC234", "a", ""))
        assertTrue(shouldClearPendingInviteForAccount("ABC234", "ABC234", "", "b"))
        assertFalse(shouldClearPendingInviteForAccount("ABC234", "XYZ999", "a", "a"))
        assertFalse(shouldClearPendingInviteForAccount(null, "ABC234", "a", "a"))
    }
}
