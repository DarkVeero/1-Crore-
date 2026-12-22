package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.groups.InviteLink
import com.example.groups.MemberHistoryDoc
import com.example.groups.finishedIsoWeeks
import com.example.ui.screens.groupHistoryWeekFloorExcess
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Round 9 Area B (groups/history/share) regression tests.
 * P2-1 timeout-as-cancellation, the landing page, rules and
 * the share chooser are network/UI paths covered by trace
 * review; the pure and prefs-level fixes are pinned here.
 */
@RunWith(RobolectricTestRunner::class)
class GroupRound9AreaBTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        GroupRepository.resetForTest(context)
    }

    @After
    fun tearDown() {
        GroupRepository.resetForTest(context)
    }

    private fun group(
        id: String = "grp_r9b",
        type: GroupType = GroupType.MAIN_DUROOD,
        todayCount: Long = 0L,
        todayKey: String = LocalDate.now().toString()
    ) = GroupItem(
        id = id,
        name = "Halqa",
        inviteCode = "ABC234",
        type = type,
        creatorUserId = "a",
        ownerUserIds = listOf("a"),
        members = listOf(
            GroupMemberProgress(
                userId = "a",
                displayName = "a",
                todayCount = todayCount,
                todayDateKey = todayKey,
                lifetimeTotalCount = todayCount,
                weeklyCount = todayCount,
                weeklyDateKey = GroupLogic.currentIsoWeekKey(LocalDate.now()),
                updatedAtMillis = 1L
            )
        ),
        serverTotalCount = null,
        createdAtMillis = 1_700_000_000_000L,
        updatedAtMillis = 100L
    )

    // P2-2: pending-delete aux values are user-keyed — B's
    // delete must not overwrite A's leave kind/invite/members,
    // and a known user's clear never touches the legacy key.
    @Test
    fun pendingDeleteAux_userKeyed() {
        GroupRepository.markPendingDeleteKind(context, "g1", "leave", "userA")
        GroupRepository.markPendingDeleteInvite(context, "g1", "ABC234", "userA")
        GroupRepository.markPendingDeleteMembers(context, "g1", listOf("userA"), "userA")

        GroupRepository.markPendingDeleteKind(context, "g1", "delete", "userB")
        GroupRepository.markPendingDeleteInvite(context, "g1", "XYZ789", "userB")
        GroupRepository.markPendingDeleteMembers(context, "g1", listOf("userB", "userC"), "userB")

        assertEquals("leave", GroupRepository.readPendingDeleteKind(context, "g1", "userA"))
        assertEquals("ABC234", GroupRepository.readPendingDeleteInvite(context, "g1", "userA"))
        assertEquals(
            listOf("userA"),
            GroupRepository.readPendingDeleteMembers(context, "g1", "userA")
        )
        assertEquals("delete", GroupRepository.readPendingDeleteKind(context, "g1", "userB"))

        // B resolving clears only B's aux; A's survives.
        GroupRepository.markPendingDeleteKind(context, "g1", "", "userB")
        assertEquals("", GroupRepository.readPendingDeleteKind(context, "g1", "userB"))
        assertEquals("leave", GroupRepository.readPendingDeleteKind(context, "g1", "userA"))

        // Legacy bare aux is invisible to a known user unless
        // the legacy entry itself is being resolved.
        GroupRepository.markPendingDeleteKind(context, "g2", "leave", "")
        assertEquals("", GroupRepository.readPendingDeleteKind(context, "g2", "userA"))
        assertEquals(
            "leave",
            GroupRepository.readPendingDeleteKind(context, "g2", "userA", allowLegacy = true)
        )
        GroupRepository.markPendingDeleteKind(context, "g2", "", "userA")
        assertEquals(
            "leave",
            GroupRepository.readPendingDeleteKind(context, "g2", "userA", allowLegacy = true)
        )
        GroupRepository.markPendingDeleteKind(
            context, "g2", "", "userA", clearLegacy = true
        )
        assertEquals(
            "",
            GroupRepository.readPendingDeleteKind(context, "g2", "userA", allowLegacy = true)
        )
    }

    // P2-3: only the floor excess missing from the day rows
    // may lift today's partition header.
    @Test
    fun weekFloorExcess_partitionSafe() {
        assertEquals(0L, groupHistoryWeekFloorExcess(100L, 100L))
        assertEquals(0L, groupHistoryWeekFloorExcess(100L, 140L))
        assertEquals(40L, groupHistoryWeekFloorExcess(140L, 100L))
        assertEquals(0L, groupHistoryWeekFloorExcess(0L, 0L))
    }

    // P3: ASCII-only codes and strict path segments, aligned
    // with the landing page.
    @Test
    fun inviteLink_asciiAndStrictSegments() {
        val host = "https://gen-lang-client-0318050933.firebaseapp.com"
        assertEquals("ABC234", InviteLink.extractCodeFromUri("$host/join/ABC234"))
        assertNull(InviteLink.extractCodeFromUri("$host/join/ABC23É"))
        assertNull(InviteLink.extractCodeFromUri("$host/join/ABC23ß"))
        assertNull(InviteLink.extractCodeFromUri("$host/join/ABC234/"))
        assertNull(InviteLink.extractCodeFromUri("$host/join//ABC234"))
        assertNull(InviteLink.extractCodeFromUri("onecrore://join/ABC234/"))
        assertEquals(
            "ABC234",
            InviteLink.extractCodeFromUri("$host/join?code=ABC234")
        )
        assertEquals(
            "ABC234",
            InviteLink.extractCodeFromUri("$host/join/?code=ABC234")
        )
    }

    // Share P3: last/genuine pattern wins over a fake code in
    // the group name; hyphenated forms do not normalize valid.
    @Test
    fun extractInviteCodeInput_genuineWins() {
        val host = "https://gen-lang-client-0318050933.firebaseapp.com"
        val message = "Invite Code: FAKE12 $host/join/FAKE12\n" +
            "Join: $host/join/ABC234\nInvite Code: ABC234"
        assertEquals("ABC234", GroupLogic.extractInviteCodeInput(message))
        assertEquals(
            "",
            GroupLogic.extractInviteCodeInput("Invite Code: ABC-234")
                .takeIf { it.length == 6 }.orEmpty()
        )
        assertTrue(
            GroupLogic.extractInviteCodeInput("$host/join/ABC234-XYZ") != "ABC234"
        )
        assertTrue(
            GroupLogic.extractInviteCodeInput("$host/join/ABC234/extra") != "ABC234"
        )
    }

    // P3: repeated custom adds cannot push a day/week past
    // 100,000,000 (the ledger/registry/history bound).
    @Test
    fun customAdds_cappedAtAddTime() = runBlocking {
        assertEquals(
            1L,
            GroupRepository.cappedGroupCountDelta(9_999_999L, listOf(99_999_999L))
        )
        assertEquals(
            0L,
            GroupRepository.cappedGroupCountDelta(5L, listOf(100_000_000L))
        )
        assertEquals(
            -5L,
            GroupRepository.cappedGroupCountDelta(-5L, listOf(100_000_000L))
        )

        val todayKey = LocalDate.now().toString()
        GroupRepository.upsertGroupLocally(
            context, group(todayCount = 99_999_999L, todayKey = todayKey)
        )
        // Round 12 Area B P3-5: a partially-applied
        // add is REPORTED as a failure carrying the
        // applied delta + updated group, never a
        // silent full success. Only 1 of 9,999,999
        // fits under the day cap; that 1 persists.
        val firstResult = GroupRepository.adjustMainGroupCount(
            context, "a", "a", "grp_r9b", 9_999_999L, todayDateKey = todayKey
        )
        assertTrue(firstResult.isFailure)
        val firstPartial = firstResult.exceptionOrNull()
            as GroupRepository.PartialGroupCountException
        assertEquals(1L, firstPartial.appliedDelta)
        assertEquals(9_999_999L, firstPartial.requestedDelta)
        val first = firstPartial.group
        assertEquals(100_000_000L, first.members.first().todayCount)
        assertEquals(100_000_000L, first.members.first().weeklyCount)
        // Round 11 Area B P3-8: a zero-applied add at
        // the cap is a clear failure, not a success.
        val second = GroupRepository.adjustMainGroupCount(
            context, "a", "a", "grp_r9b", 9_999_999L, todayDateKey = todayKey
        )
        assertTrue(second.isFailure)
        val ledgerDay = GroupRepository
            .readGroupDailyLedgerForGroup(context, "grp_r9b", "a")[todayKey] ?: 0L
        assertEquals(100_000_000L, ledgerDay)

        GroupRepository.upsertGroupLocally(
            context,
            group(
                id = "grp_r9b_zikr",
                type = GroupType.CUSTOM_ZIKR,
                todayCount = 99_999_999L,
                todayKey = todayKey
            )
        )
        // Same partial report on the custom-zikr path.
        val zikrResult = GroupRepository.incrementCustomZikrGroup(
            context, "a", "a", "grp_r9b_zikr", 9_999_999L,
            todayDateKey = todayKey
        )
        assertTrue(zikrResult.isFailure)
        val zikrPartial = zikrResult.exceptionOrNull()
            as GroupRepository.PartialGroupCountException
        assertEquals(1L, zikrPartial.appliedDelta)
        assertEquals(9_999_999L, zikrPartial.requestedDelta)
        val zikr = zikrPartial.group
        assertEquals(100_000_000L, zikr.members.first().todayCount)
        assertEquals(100_000_000L, zikr.members.first().weeklyCount)
    }

    // P3: finished ISO week sublabel uses the ISO week-based
    // year (2025-W01 starts 30 Dec 2024).
    @Test
    fun finishedIsoWeeks_isoYearLabel() {
        val histories = mapOf(
            "a" to MemberHistoryDoc(
                userId = "a",
                days = mapOf("2024-12-30" to 5L)
            )
        )
        val weeks = finishedIsoWeeks(histories, LocalDate.of(2025, 1, 13))
        assertEquals(1, weeks.size)
        assertTrue(
            "sublabel was ${weeks.first().sublabel}",
            weeks.first().sublabel.startsWith("Week 1 · 2025 ·")
        )
    }
}
