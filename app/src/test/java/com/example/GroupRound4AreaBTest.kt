package com.example

import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.groups.PendingInviteStore
import com.example.groups.mergeMemberHistoryDaysForPush
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 4 Area B (groups/invite) regression tests — pure logic
 * seams for the P1/P2/P3 fixes. Rules arms, cloud transactions
 * and worker/UI paths are covered by trace review; these pin the
 * decision logic the client and rules must agree on.
 */
class GroupRound4AreaBTest {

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

    private fun memberMap(uid: String, lifetime: Long) = mapOf<String, Any?>(
        "userId" to uid,
        "displayName" to uid,
        "todayCount" to 0L,
        "todayDateKey" to "2026-12-15",
        "lifetimeTotalCount" to lifetime,
        "weeklyCount" to 0L,
        "weeklyDateKey" to "",
        "updatedAtMillis" to 1L
    )

    private fun doc(memberIds: List<String>, members: List<Map<String, Any?>>) =
        mapOf<String, Any?>(
            "name" to "Halqa",
            "inviteCode" to "ABC234",
            "type" to "main_durood",
            "zikrName" to "",
            "targetCount" to 100_000L,
            "creatorUserId" to "gone",
            "ownerUserIds" to listOf("gone"),
            "memberIds" to memberIds,
            "members" to members,
            "serverTotalCount" to 999_999L,
            "createdAtMillis" to 1_700_000_000_000L,
            "updatedAtMillis" to 100L
        )

    // P1: parse reconciles members[] against memberIds — order by
    // memberIds (earliest first), dedupe, drop non-member rows,
    // synthesize missing rows. Ghosts never inflate the total or
    // become the heal owner/creator.
    @Test
    fun parse_reconcilesMembersAgainstMemberIds() {
        val parsed = GroupRepository.parseFirestoreGroupDocForTest(
            "grp_test",
            doc(
                memberIds = listOf("b", "a", "b", "c"),
                members = listOf(
                    memberMap("a", lifetime = 10L),
                    memberMap("ghost", lifetime = 500L),
                    memberMap("b", lifetime = 5L),
                    memberMap("b", lifetime = 7L)
                )
            )
        )!!
        assertEquals(listOf("b", "a", "c"), parsed.members.map { it.userId })
        // Duplicate b keeps the strongest row; ghost dropped;
        // missing c synthesized at zero.
        assertEquals(7L, parsed.members[0].lifetimeTotalCount)
        assertEquals(17L, parsed.effectiveGroupTotal)
        // Earliest = memberIds[0] for owner/creator heals.
        assertEquals(listOf("b"), parsed.effectiveOwnerUserIds())
    }

    // P1: legacy doc without memberIds — deduped rows stand.
    @Test
    fun parse_noMemberIdsDedupesRows() {
        val parsed = GroupRepository.parseFirestoreGroupDocForTest(
            "grp_test",
            doc(
                memberIds = emptyList(),
                members = listOf(
                    memberMap("a", lifetime = 10L),
                    memberMap("a", lifetime = 3L),
                    memberMap("b", lifetime = 5L)
                )
            )
        )!!
        assertEquals(listOf("a", "b"), parsed.members.map { it.userId })
        assertEquals(15L, parsed.effectiveGroupTotal)
    }

    // P1: a reconciled write carries memberIds == members order,
    // deduped — the shape the set-based rules arms accept.
    @Test
    fun reconciledWrite_memberIdsMatchMembers() {
        val parsed = GroupRepository.parseFirestoreGroupDocForTest(
            "grp_test",
            doc(
                memberIds = listOf("b", "a", "b"),
                members = listOf(memberMap("a", lifetime = 10L))
            )
        )!!
        val map = GroupRepository.groupFirestoreMapForTest(parsed)
        assertEquals(listOf("b", "a"), map["memberIds"])
        // Round 6 Area B P1: b's row was synthesized
        // at parse (no members[] row in the doc) and
        // a synthesized ZERO row is never written
        // back — the uid stays in memberIds only, so
        // the write cannot wipe b's real history doc.
        @Suppress("UNCHECKED_CAST")
        val rows = map["members"] as List<Map<String, Any?>>
        assertEquals(listOf("a"), rows.map { it["userId"] })
        assertEquals(10L, map["serverTotalCount"])
    }

    // P2 mirror: today/week-only excess (lifetime still above the
    // doc total) self-cleans once aggregates are server-confirmed;
    // unconfirmed it is preserved.
    @Test
    fun mirrorPush_todayWeekExcessSelfCleansWhenConfirmed() {
        val today = LocalDate.of(2026, 12, 15)
        // Lifetime 200 covers the doc, but today/weekly say 10 —
        // the doc's 106 today is leak shifted into this week.
        val self = member("me", lifetime = 200L, today = 10L, weekly = 10L)
        val docDays = mapOf("2026-12-15" to 106L, "2026-12-01" to 50L)
        val confirmed = mergeMemberHistoryDaysForPush(
            existingDocDays = docDays,
            ledgerDays = mapOf("2026-12-15" to 10L),
            groupCreatedAtMillis = 0L,
            member = self,
            today = today,
            aggregatesConfirmed = true
        )
        assertEquals(10L, confirmed["2026-12-15"])
        assertEquals(50L, confirmed["2026-12-01"])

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

    // P3 owner retry: the intent delta merges onto the fresh
    // cloud base — a concurrent owner's addition survives, a
    // concurrent removal stays removed.
    @Test
    fun mergeOwnerIntent_preservesConcurrentChanges() {
        // Actor saw [a, b], proposed [a, b, c]; meanwhile d was
        // added in the cloud. Result keeps d.
        assertEquals(
            listOf("a", "b", "d", "c"),
            GroupRepository.mergeOwnerIntent(
                cloudOwners = listOf("a", "b", "d"),
                intentBase = listOf("a", "b"),
                intentProposed = listOf("a", "b", "c")
            )
        )
        // Actor saw [a, b, c], proposed [a, c] (demote b);
        // meanwhile d was added. b goes, d stays.
        assertEquals(
            listOf("a", "c", "d"),
            GroupRepository.mergeOwnerIntent(
                cloudOwners = listOf("a", "b", "c", "d"),
                intentBase = listOf("a", "b", "c"),
                intentProposed = listOf("a", "c")
            )
        )
        // Concurrent demotion of c is not undone by an unrelated
        // addition intent.
        assertEquals(
            listOf("a", "b", "d"),
            GroupRepository.mergeOwnerIntent(
                cloudOwners = listOf("a", "b"),
                intentBase = listOf("a", "b", "c"),
                intentProposed = listOf("a", "b", "c", "d")
            )
        )
        // Legacy pending flag (no intent base): absolute list.
        assertEquals(
            listOf("a", "c"),
            GroupRepository.mergeOwnerIntent(
                cloudOwners = listOf("a", "b", "d"),
                intentBase = null,
                intentProposed = listOf("a", "c", "c")
            )
        )
    }

    // P3 merge: pending rename intent survives a remote-newer
    // merge (another member's tap bumped the cloud time).
    @Test
    fun merge_preservesPendingRename() {
        val local = group(members = listOf(member("a")), updatedAtMillis = 200L)
            .copy(name = "New Name")
        val remote = group(members = listOf(member("a")), updatedAtMillis = 300L)
            .copy(name = "Old Name")
        assertEquals(
            "Old Name",
            GroupRepository.mergeRemoteAndLocalGroup(local, remote).name
        )
        assertEquals(
            "New Name",
            GroupRepository.mergeRemoteAndLocalGroup(
                local, remote, preserveLocalName = true
            ).name
        )
    }

    // P3: pending invite TTL is bounded (account binding and
    // expiry behavior live in PendingInviteStore.peek).
    @Test
    fun pendingInvite_ttlBounded() {
        assertTrue(PendingInviteStore.PENDING_INVITE_TTL_MILLIS in 1..(30L * 24 * 60 * 60 * 1000))
        assertNull(
            GroupRepository.parseFirestoreGroupDocForTest("grp_test", null)
        )
    }
}
