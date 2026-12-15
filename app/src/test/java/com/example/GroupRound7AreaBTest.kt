package com.example

import com.example.groups.GroupCelebrationStore
import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.notifications.rankClosedWeekTopThreeByMember
import com.example.ui.screens.hubJoinCodeAlreadyMember
import com.example.ui.screens.hubJoinEnabled
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 7 Area B (groups/invite) regression tests — pure
 * logic seams for the P1/P2/P3 fixes. Rules arms (stats
 * dedupe heal), cloud transactions (last-member NotOwner
 * self-leave, sole-removal invite delete), refresh/listener
 * handling (bulk owed joins, malformed remote, invite-delete
 * live void, pending-leave preservation), worker ranking
 * cadence and ViewModel generation/membership guards are
 * covered by trace review; these pin the decision logic.
 * Rules deploy is still pending.
 */
class GroupRound7AreaBTest {

    private fun member(
        userId: String,
        lifetime: Long = 0L,
        weekly: Long = 0L,
        weeklyKey: String = "",
        updatedAtMillis: Long = 1L
    ) = GroupMemberProgress(
        userId = userId,
        displayName = userId,
        todayCount = 0L,
        todayDateKey = "2026-12-15",
        lifetimeTotalCount = lifetime,
        weeklyCount = weekly,
        weeklyDateKey = weeklyKey,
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

    // P1 weekly key: ISO week keys validate as weeks, never
    // as dates; impossible weeks are rejected.
    @Test
    fun weeklyKey_isoValidation() {
        val key = GroupLogic.currentIsoWeekKey(LocalDate.of(2026, 12, 15))
        assertTrue(GroupRepository.isValidIsoWeekKey(key))
        assertTrue(GroupRepository.isValidIsoWeekKey("2026-W01"))
        assertFalse(GroupRepository.isValidIsoWeekKey("2026-12-15"))
        assertFalse(GroupRepository.isValidIsoWeekKey("2026-W00"))
        assertFalse(GroupRepository.isValidIsoWeekKey("2026-W54"))
        assertFalse(GroupRepository.isValidIsoWeekKey("2026-W5"))
        assertFalse(GroupRepository.isValidIsoWeekKey("not-a-week"))
        assertFalse(GroupRepository.isValidIsoWeekKey(""))
    }

    // P1 weekly key: a cloud parse keeps the ISO weekly key
    // (and therefore the effective weekly count); a garbage
    // key still clears.
    @Test
    fun parse_weeklyKeySurvives() {
        val weekKey = GroupLogic.currentIsoWeekKey(LocalDate.of(2026, 12, 15))
        fun memberMap(uid: String, weeklyKey: String) = mapOf<String, Any?>(
            "userId" to uid,
            "displayName" to uid,
            "todayCount" to 0L,
            "todayDateKey" to "2026-12-15",
            "lifetimeTotalCount" to 500L,
            "weeklyCount" to 300L,
            "weeklyDateKey" to weeklyKey,
            "updatedAtMillis" to 1L
        )
        val parsed = GroupRepository.parseFirestoreGroupDocForTest(
            "grp_test",
            mapOf<String, Any?>(
                "name" to "Halqa",
                "inviteCode" to "ABC234",
                "type" to "main_durood",
                "zikrName" to "",
                "targetCount" to 100_000L,
                "creatorUserId" to "a",
                "ownerUserIds" to listOf("a"),
                "memberIds" to listOf("a", "b"),
                "members" to listOf(
                    memberMap("a", weekKey),
                    memberMap("b", "2026-12-15")
                ),
                "serverTotalCount" to 1_000L,
                "createdAtMillis" to 1_700_000_000_000L,
                "updatedAtMillis" to 100L
            )
        )!!
        assertEquals(weekKey, parsed.members[0].weeklyDateKey)
        assertEquals(300L, parsed.members[0].effectiveWeeklyCount(weekKey))
        assertEquals("", parsed.members[1].weeklyDateKey)
        assertEquals(0L, parsed.members[1].effectiveWeeklyCount(weekKey))
    }

    // P1 bulk owed joins: the merge the bulk refresh now
    // runs preserves the owed joiner (and their owner slot).
    @Test
    fun bulkMerge_owedJoinerPreserved() {
        val local = group(
            listOf(member("a", lifetime = 100L), member("b", lifetime = 50L)),
            owners = listOf("a", "b")
        )
        val remote = group(
            listOf(member("a", lifetime = 100L)),
            updatedAtMillis = 200L
        )
        val merged = GroupRepository.mergeRemoteAndLocalGroup(
            local, remote,
            preserveLocalOnlyMemberIds = setOf("b"),
            preserveLocalOwners = true
        )
        assertEquals(listOf("a", "b"), merged.members.map { it.userId })
        assertEquals(listOf("a", "b"), merged.ownerUserIds)
    }

    // P1 owed owners: a proposed owner whose join is owed
    // waits; once they are a cloud member it proceeds.
    @Test
    fun owedOwner_waitsForJoin() {
        assertTrue(
            GroupRepository.ownerIntentWaitsForOwedJoin(
                proposedOwnerUserIds = listOf("a", "b"),
                cloudMemberUserIds = listOf("a"),
                pendingJoinUserIds = setOf("b")
            )
        )
        assertFalse(
            GroupRepository.ownerIntentWaitsForOwedJoin(
                proposedOwnerUserIds = listOf("a", "b"),
                cloudMemberUserIds = listOf("a", "b"),
                pendingJoinUserIds = setOf("b")
            )
        )
        assertFalse(
            GroupRepository.ownerIntentWaitsForOwedJoin(
                proposedOwnerUserIds = listOf("a"),
                cloudMemberUserIds = listOf("a"),
                pendingJoinUserIds = setOf("b")
            )
        )
    }

    // P2 outcome merge: a dirty local-only real member
    // survives the outcome merge; pending-removed still wins.
    @Test
    fun outcomeMerge_dirtyLocalOnlyMemberPreserved() {
        val local = group(
            listOf(
                member("a", lifetime = 100L),
                member("b", lifetime = 50L),
                member("c", lifetime = 30L)
            )
        )
        val outcome = group(
            listOf(member("a", lifetime = 100L)),
            updatedAtMillis = 200L
        )
        val merged = GroupRepository.mergeOutcomeGroup(
            local = local,
            outcome = outcome,
            dirtyUserIds = setOf("b", "c"),
            pendingRemovedUserIds = setOf("c")
        )
        assertEquals(listOf("a", "b"), merged.members.map { it.userId })
        // Without dirty/pending-join proof the outcome stands.
        val plain = GroupRepository.mergeOutcomeGroup(local, outcome)
        assertEquals(listOf("a"), plain.members.map { it.userId })
    }

    // P2 celebration prune: oldest seen stamps go first,
    // the just-seen id always survives, legacy ids parse.
    @Test
    fun celebration_pruneOldestSeenFirst() {
        val ids = (1..600).map { "id-$it|${it * 1_000L}" }.toSet()
        val pruned = GroupCelebrationStore.pruneSeenIds(ids, "id-600")
        assertEquals(GroupCelebrationStore.MAX_SEEN_CELEBRATION_IDS, pruned.size)
        assertTrue(pruned.any { GroupCelebrationStore.seenIdOf(it) == "id-600" })
        assertTrue(pruned.any { GroupCelebrationStore.seenIdOf(it) == "id-599" })
        assertFalse(pruned.any { GroupCelebrationStore.seenIdOf(it) == "id-1" })
        assertEquals("legacy-id", GroupCelebrationStore.seenIdOf("legacy-id"))
        assertEquals(0L, GroupCelebrationStore.seenStampOf("legacy-id"))
        assertEquals(
            "grp_1_weekly_target_2026-W51_complete",
            GroupCelebrationStore.seenIdOf(
                "grp_1_weekly_target_2026-W51_complete|123456"
            )
        )
    }

    // P2 history bounds: invalid/future keys and overflow
    // counts are bounded; the newest 4000 days survive.
    @Test
    fun historyDays_bounded() {
        val today = LocalDate.of(2026, 12, 15)
        val bounded = GroupRepository.boundedHistoryDays(
            mapOf(
                "2026-12-15" to Long.MAX_VALUE,
                "2026-12-14" to 50L,
                "2026-12-16" to 999L,
                "2026-13-01" to 999L,
                "garbage" to 999L,
                "2026-12-13" to 0L,
                "2026-12-12" to -5L
            ),
            today = today
        )
        assertEquals(
            mapOf("2026-12-15" to 100_000_000L, "2026-12-14" to 50L),
            bounded
        )
        val withZero = GroupRepository.boundedHistoryDays(
            mapOf("2026-12-13" to 0L),
            today = today,
            keepZeroDays = true
        )
        assertEquals(mapOf("2026-12-13" to 0L), withZero)
        val many = (0 until 5_000).associate { offset ->
            today.minusDays(offset.toLong()).toString() to 1L
        }
        val capped = GroupRepository.boundedHistoryDays(many, today = today)
        assertEquals(4_000, capped.size)
        assertTrue(today.toString() in capped)
    }

    // P2 Top3 tie uid: same name + same count ranks by uid
    // on every phone.
    @Test
    fun top3_tieBreaksByUid() {
        val ranked = rankClosedWeekTopThreeByMember(
            listOf(
                Triple("uid-b", "Ahmad", 100L),
                Triple("uid-a", "Ahmad", 100L),
                Triple("uid-c", "Bilal", 100L),
                Triple("uid-d", "Zaid", 0L)
            )
        )
        assertEquals(
            listOf("uid-a", "uid-b", "uid-c"),
            ranked.map { it.first }
        )
    }

    // P3 hub join enable: a valid code enables Join
    // regardless of the (possibly stale) slot count; an
    // already-member code is recognised.
    @Test
    fun hubJoin_enabledAndAlreadyMember() {
        assertTrue(hubJoinEnabled("ABC234", isJoiningGroup = false))
        assertFalse(hubJoinEnabled("ABC234", isJoiningGroup = true))
        assertFalse(hubJoinEnabled("AB", isJoiningGroup = false))
        val groups = listOf(group(listOf(member("a"))))
        assertTrue(hubJoinCodeAlreadyMember("ABC234", groups))
        assertFalse(hubJoinCodeAlreadyMember("XYZ789", groups))
        assertFalse(hubJoinCodeAlreadyMember("", groups))
    }
}
