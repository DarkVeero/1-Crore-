package com.example

import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.groups.sanitizedSelfGroupDaysMerge
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Round 22 Area B regression tests. Rules-side padded
 * revocation retention / trimmed get+join gates and the
 * duplicate-row presence proof are pinned in
 * firestore.test.js; the copy-helper exact-only contract
 * is pinned in GroupRound21AreaBTest / ExampleUnitTest.
 * Written, not run (per task instruction).
 */
class GroupRound22AreaBTest {

    private val today: LocalDate = LocalDate.of(2026, 12, 15)
    private val todayKey: String = today.toString()
    private val yesterdayKey: String = today.minusDays(1).toString()
    private val weekKey: String = GroupLogic.currentIsoWeekKey(today)

    private fun member(
        userId: String = "a",
        lifetime: Long = 0L,
        todayCount: Long = 0L,
        weekly: Long = 0L,
        updatedAtMillis: Long = 1_000L,
        synthesized: Boolean = false,
        displayName: String = userId,
        joinedAtMillis: Long = 500L
    ) = GroupMemberProgress(
        userId = userId,
        displayName = displayName,
        todayCount = todayCount,
        todayDateKey = todayKey,
        lifetimeTotalCount = lifetime,
        weeklyCount = weekly,
        weeklyDateKey = weekKey,
        updatedAtMillis = updatedAtMillis,
        joinedAtMillis = joinedAtMillis,
        statsRowSynthesized = synthesized
    )

    private fun group(
        members: List<GroupMemberProgress>,
        extras: List<Any?> = emptyList()
    ) = GroupItem(
        id = "grp_r22b",
        name = "Halqa",
        inviteCode = "ABC234",
        type = GroupType.MAIN_DUROOD,
        creatorUserId = members.first().userId,
        ownerUserIds = listOf(members.first().userId),
        members = members,
        createdAtMillis = 1_000L,
        updatedAtMillis = 1_000L,
        rawExtraMemberRows = extras
    )

    // P3: the self-history merge caps to the FRESH member
    // row. Taps landed during the doc fetch raised today
    // 10 -> 15 (ledger already fresh at 15); sanitizing
    // against the captured stale row cut today back to
    // 10. The fresh row keeps the taps and the doc day.
    @Test
    fun selfMerge_freshMemberCapKeepsTapsDuringFetch() {
        // Weekly includes yesterday's 5 in both rows.
        val staleMember = member(
            lifetime = 20L, todayCount = 10L, weekly = 15L
        )
        val freshMember = member(
            lifetime = 25L, todayCount = 15L, weekly = 20L
        )
        val freshLedger = mapOf(todayKey to 15L)
        val docDays = mapOf(yesterdayKey to 5L)

        assertEquals(
            mapOf(todayKey to 10L, yesterdayKey to 5L),
            sanitizedSelfGroupDaysMerge(
                freshLedger, docDays, emptyMap(), staleMember, today
            )
        )
        assertEquals(
            mapOf(todayKey to 15L, yesterdayKey to 5L),
            sanitizedSelfGroupDaysMerge(
                freshLedger, docDays, emptyMap(), freshMember, today
            )
        )
        // An explicit-reduce day still wins exactly under
        // the fresh cap.
        assertEquals(
            mapOf(todayKey to 12L, yesterdayKey to 5L),
            sanitizedSelfGroupDaysMerge(
                freshLedger, docDays,
                mapOf(todayKey to 12L), freshMember, today
            )
        )
    }

    // P2 client half: duplicate-extra winner rows ride
    // FIRST in members[] so the rules presence scan
    // (first 32 incoming rows) finds the proof row even
    // when the winner is deep in a large group. Here the
    // synthesized member materialized (own row written,
    // capacity 0), so the duplicate extra of m39 drops
    // and m39's winner row must be in scan range.
    // memberIds (join order) is untouched.
    @Test
    fun duplicateWinnerRow_ridesFirstInLargeGroup() {
        val members = (0..39).map { member("m$it") } +
            member("synth", lifetime = 500L, todayCount = 500L, weekly = 500L)
        val duplicateM39 = mapOf<String, Any?>(
            "userId" to "m39", "displayName" to "m39",
            "todayCount" to 0L, "todayDateKey" to todayKey,
            "lifetimeTotalCount" to 7L, "weeklyCount" to 0L,
            "weeklyDateKey" to weekKey, "updatedAtMillis" to 900L
        )
        val map = GroupRepository.groupFirestoreMapForTest(
            group(members, extras = listOf(duplicateM39))
        )
        @Suppress("UNCHECKED_CAST")
        val rows = map["members"] as List<Any?>
        assertEquals(members.size, rows.size)
        assertFalse(rows.contains(duplicateM39))
        @Suppress("UNCHECKED_CAST")
        val firstRow = rows[0] as Map<String, Any?>
        assertEquals("m39", firstRow["userId"])
        // Join order in memberIds is exactly as before.
        assertEquals(
            members.map { it.userId },
            map["memberIds"]
        )
    }
}
