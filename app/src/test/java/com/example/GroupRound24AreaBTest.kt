package com.example

import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupType
import com.example.groups.MemberHistoryDoc
import com.example.groups.freshPeriodHistories
import com.example.ui.screens.buildCombinedGroupDays
import com.example.ui.screens.extractCopyableInviteLink
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 24 Area B regression tests. P3: period/group
 * histories are judged against the FRESH roster —
 * retained/fetched docs merged unfiltered, so a removed
 * member kept contributing to group totals and a
 * removed/switched viewer kept seeing them (the load
 * had no actor fence and read the raw getGroupById
 * registry copy). The load/navigation wiring (actor
 * fence, getGroupsForUser fresh reads, clear +
 * auto-back on absence) is trace-reviewed; the pure
 * fresh-roster judge and the screen merge filter are
 * pinned here. Copy-full-link is pinned unchanged.
 * Written, not run (per task instruction).
 */
class GroupRound24AreaBTest {

    private val today: LocalDate = LocalDate.of(2026, 12, 15)
    private val todayKey: String = today.toString()
    private val yesterdayKey: String = today.minusDays(1).toString()
    private val weekKey: String = GroupLogic.currentIsoWeekKey(today)

    private fun member(
        userId: String,
        lifetime: Long = 0L,
        todayCount: Long = 0L,
        weekly: Long = 0L,
        joinedAtMillis: Long = 0L
    ) = GroupMemberProgress(
        userId = userId,
        displayName = userId,
        todayCount = todayCount,
        todayDateKey = todayKey,
        lifetimeTotalCount = lifetime,
        weeklyCount = weekly,
        weeklyDateKey = weekKey,
        updatedAtMillis = 1_000L,
        joinedAtMillis = joinedAtMillis
    )

    private fun group(
        members: List<GroupMemberProgress>,
        type: GroupType = GroupType.MAIN_DUROOD,
        createdAtMillis: Long = 0L
    ) = GroupItem(
        id = "grp_r24b",
        name = "Halqa",
        inviteCode = "ABC234",
        type = type,
        creatorUserId = "a",
        ownerUserIds = listOf("a"),
        members = members,
        createdAtMillis = createdAtMillis,
        updatedAtMillis = 1_000L
    )

    private fun doc(
        userId: String,
        days: Map<String, Long>
    ) = MemberHistoryDoc(
        userId = userId,
        displayName = userId,
        dailyTarget = 0,
        days = days,
        updatedAtMillis = 1_000L
    )

    // Removed member: their retained doc drops out;
    // remaining docs re-sanitize against FRESH caps.
    @Test
    fun periodHistories_removedMemberDroppedFreshCaps() {
        val fresh = group(
            listOf(
                member(
                    "a", lifetime = 100L, todayCount = 10L,
                    weekly = 50L
                ),
                member(
                    "b", lifetime = 100L, todayCount = 5L,
                    weekly = 50L
                )
            )
        )
        val retained = mapOf(
            "a" to doc(
                "a",
                mapOf(todayKey to 999L, yesterdayKey to 999L)
            ),
            "b" to doc("b", mapOf(todayKey to 5L)),
            // Removed since the retained load.
            "c" to doc("c", mapOf(todayKey to 500L))
        )
        val judged = freshPeriodHistories(retained, fresh, "a", today)
        assertEquals(setOf("a", "b"), judged?.keys)
        assertEquals(
            mapOf(todayKey to 10L, yesterdayKey to 40L),
            judged?.get("a")?.days
        )
        assertEquals(mapOf(todayKey to 5L), judged?.get("b")?.days)
    }

    // Removed viewer / auth switch (viewer not on the
    // fresh roster), no group, blank viewer, custom-zikr
    // group: display nothing — the caller clears and
    // auto-backs.
    @Test
    fun periodHistories_absentViewerDisplaysNothing() {
        val retained = mapOf(
            "a" to doc("a", mapOf(todayKey to 5L)),
            "b" to doc("b", mapOf(todayKey to 5L))
        )
        val roster = listOf(
            member("a", lifetime = 100L, todayCount = 10L, weekly = 50L),
            member("b", lifetime = 100L, todayCount = 10L, weekly = 50L)
        )
        // Viewer removed from the fresh roster.
        assertNull(
            freshPeriodHistories(
                retained, group(listOf(roster[1])), "a", today
            )
        )
        // Auth switched to an account not on the roster.
        assertNull(
            freshPeriodHistories(retained, group(roster), "z", today)
        )
        assertNull(freshPeriodHistories(retained, null, "a", today))
        assertNull(
            freshPeriodHistories(retained, group(roster), "", today)
        )
        assertNull(
            freshPeriodHistories(
                retained,
                group(roster, type = GroupType.CUSTOM_ZIKR),
                "a", today
            )
        )
    }

    // A doc parked under a current member's key but
    // naming a removed/other user never rides in
    // (mergedDays sums doc values, not keys).
    @Test
    fun periodHistories_keyDocMismatchDropped() {
        val fresh = group(
            listOf(
                member(
                    "a", lifetime = 100L, todayCount = 10L,
                    weekly = 50L
                ),
                member(
                    "b", lifetime = 100L, todayCount = 10L,
                    weekly = 50L
                )
            )
        )
        val retained = mapOf(
            "a" to doc("a", mapOf(todayKey to 3L)),
            "b" to doc("c", mapOf(todayKey to 500L))
        )
        val judged = freshPeriodHistories(retained, fresh, "a", today)
        assertEquals(setOf("a"), judged?.keys)
    }

    // Pre-join days drop on the FRESH join date.
    @Test
    fun periodHistories_freshJoinDateFilters() {
        val joined = today.minusDays(1)
            .atStartOfDay(ZoneId.systemDefault())
            .toInstant().toEpochMilli()
        val fresh = group(
            listOf(
                member(
                    "a", lifetime = 1_000L, todayCount = 100L,
                    weekly = 1_000L, joinedAtMillis = joined
                )
            )
        )
        val retained = mapOf(
            "a" to doc(
                "a",
                mapOf(
                    today.minusDays(2).toString() to 5L,
                    yesterdayKey to 5L,
                    todayKey to 5L
                )
            )
        )
        assertEquals(
            mapOf(yesterdayKey to 5L, todayKey to 5L),
            freshPeriodHistories(retained, fresh, "a", today)
                ?.get("a")?.days
        )
    }

    // Screen merge: only fresh member ids merge; a
    // removed member's retained doc and a key/doc
    // mismatch contribute nothing. The members[] today
    // floor still applies for the fresh roster.
    @Test
    fun combinedDays_freshMemberIdsOnly() {
        val histories = mapOf(
            "a" to doc("a", mapOf(todayKey to 3L)),
            "b" to doc("b", mapOf(todayKey to 4L)),
            "c" to doc("c", mapOf(todayKey to 500L)),
            "d" to doc("c", mapOf(todayKey to 500L))
        )
        val days = buildCombinedGroupDays(
            histories, today, todayFloor = 0L,
            memberIds = setOf("a", "b", "d")
        )
        assertEquals(1, days.size)
        assertEquals(todayKey, days[0].dateKey)
        assertEquals(7L, days[0].count)
        // Empty fresh roster (viewer absent): nothing
        // merges, floor is the caller's 0.
        assertTrue(
            buildCombinedGroupDays(
                histories, today, todayFloor = 0L,
                memberIds = emptySet()
            ).isEmpty()
        )
        // Floor still lifts today for a fresh roster.
        val floored = buildCombinedGroupDays(
            histories, today, todayFloor = 10L,
            memberIds = setOf("a", "b")
        )
        assertEquals(10L, floored[0].count)
    }

    // Owner order kept: copy = the FULL invite link,
    // never the bare code.
    @Test
    fun copyFullLink_unchanged() {
        assertEquals(
            "https://gen-lang-client-0318050933.firebaseapp.com/join/ABC234",
            extractCopyableInviteLink("ABC234")
        )
    }
}
