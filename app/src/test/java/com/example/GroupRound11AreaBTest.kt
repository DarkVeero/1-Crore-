package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupRepository
import com.example.groups.GroupType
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
 * Round 11 Area B (groups/history/share) regression tests.
 * P2-1's cancellation verify-reconcile, P3-1's manifest /
 * hosting /JOIN variants and P3-3/4/5's landing-page flow
 * are network/platform/JS paths covered by trace review
 * (landing simulated in Node); the pure classifier and
 * the prefs-level fixes are pinned here.
 */
@RunWith(RobolectricTestRunner::class)
class GroupRound11AreaBTest {

    private lateinit var context: Context
    private val today: LocalDate = LocalDate.now()
    private val todayKey: String = today.toString()
    private val weekKey: String = GroupLogic.currentIsoWeekKey(today)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        TestAuthSeed.clear()
        GroupRepository.resetForTest(context)
    }

    @After
    fun tearDown() {
        TestAuthSeed.clear()
        GroupRepository.resetForTest(context)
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
        id: String = "grp_r11b",
        members: List<GroupMemberProgress> = listOf(member()),
        type: GroupType = GroupType.MAIN_DUROOD
    ) = GroupItem(
        id = id,
        name = "Halqa",
        inviteCode = "ABC234",
        type = type,
        creatorUserId = "a",
        ownerUserIds = listOf("a"),
        members = members,
        serverTotalCount = null,
        createdAtMillis = 1_700_000_000_000L,
        updatedAtMillis = 100L
    )

    // P2-1: the commit-landed proof is an exact counted-
    // field match; anything else (or no attempted row)
    // must not reconcile the baseline.
    @Test
    fun statsPushCommitProof_exactMatchOnly() {
        val attempted = member(
            todayCount = 501L, lifetime = 1501L, weekly = 501L,
            updatedAt = 200L
        )
        assertTrue(
            GroupRepository.statsPushCommittedOnServer(
                attempted.copy(updatedAtMillis = 999L), attempted
            )
        )
        assertFalse(
            GroupRepository.statsPushCommittedOnServer(
                attempted.copy(lifetimeTotalCount = 1500L), attempted
            )
        )
        assertFalse(
            GroupRepository.statsPushCommittedOnServer(
                attempted.copy(todayCount = 500L), attempted
            )
        )
        assertFalse(
            GroupRepository.statsPushCommittedOnServer(null, attempted)
        )
        assertFalse(
            GroupRepository.statsPushCommittedOnServer(attempted, null)
        )
    }

    // P2-2: adjust seeds today's ledger from the member
    // row first — reinstall (today 500, ledger empty) then
    // one tap must land ledger 501, never 1; a reduce
    // moves from 500, not clamped to 0.
    @Test
    fun adjust_seedsLedgerTodayBeforeDelta() = runBlocking {
        GroupRepository.upsertGroupLocally(
            context,
            group(
                members = listOf(
                    member(todayCount = 500L, lifetime = 500L, weekly = 500L)
                )
            )
        )
        assertTrue(
            GroupRepository.readGroupDailyLedgerForGroup(
                context, "grp_r11b", "a"
            ).isEmpty()
        )
        val added = GroupRepository.adjustMainGroupCount(
            context, "a", "a", "grp_r11b", 1L, todayDateKey = todayKey
        ).getOrThrow()
        assertEquals(501L, added.members.first().todayCount)
        assertEquals(
            mapOf(todayKey to 501L),
            GroupRepository.readGroupDailyLedgerForGroup(
                context, "grp_r11b", "a"
            )
        )

        GroupRepository.upsertGroupLocally(
            context,
            group(
                id = "grp_r11b_reduce",
                members = listOf(
                    member(todayCount = 500L, lifetime = 500L, weekly = 500L)
                )
            )
        )
        val reduced = GroupRepository.adjustMainGroupCount(
            context, "a", "a", "grp_r11b_reduce", -10L,
            todayDateKey = todayKey
        ).getOrThrow()
        assertEquals(490L, reduced.members.first().todayCount)
        assertEquals(
            mapOf(todayKey to 490L),
            GroupRepository.readGroupDailyLedgerForGroup(
                context, "grp_r11b_reduce", "a"
            )
        )
    }

    // P3-2: query-form invite links resolve in the manual
    // join box; malformed/foreign/duplicate forms do not.
    @Test
    fun extractInviteCode_queryForm() {
        val host =
            "https://gen-lang-client-0318050933.firebaseapp.com"
        assertEquals(
            "ABC234",
            GroupLogic.extractInviteCodeInput("$host/join?code=ABC234")
        )
        assertEquals(
            "ABC234",
            GroupLogic.extractInviteCodeInput("$host/join/?code=abc234")
        )
        assertEquals(
            "ABC234",
            GroupLogic.extractInviteCodeInput("$host/JOIN?code=ABC234")
        )
        assertEquals(
            "ABC234",
            GroupLogic.extractInviteCodeInput(
                "onecrore://join?code=ABC234"
            )
        )
        // Last invite link in the pasted text wins, any form.
        assertEquals(
            "ABC234",
            GroupLogic.extractInviteCodeInput(
                "old $host/join/ZZZ999 new $host/join?code=ABC234"
            )
        )
        // Duplicate code= is rejected (landing/InviteLink parity):
        // extraction must not resolve to either code.
        val duplicate = GroupLogic.extractInviteCodeInput(
            "$host/join?code=ABC234&code=XYZ789"
        )
        assertFalse(duplicate == "ABC234" || duplicate == "XYZ789")
        assertFalse(
            GroupLogic.extractInviteCodeInput(
                "https://example.com/join?code=ABC234"
            ) == "ABC234"
        )
        assertFalse(
            GroupLogic.extractInviteCodeInput(
                "$host/join?code=ABC2345"
            ) == "ABC234"
        )
    }

    // P3-6: a local (offline-join) outcome merge must not
    // advance other members' baselines to non-cloud rows;
    // a cloud outcome still does.
    @Test
    fun localOutcomeMerge_doesNotAdvanceBaselines() {
        val local = group(
            members = listOf(
                member("a"),
                member("b", todayCount = 9L, lifetime = 9L, weekly = 9L)
            )
        )
        GroupRepository.upsertGroupLocally(context, local)
        GroupRepository.mergeOutcomePreservingLocalIntent(
            context, local, "a", outcomeFromCloud = false
        )
        assertNull(
            GroupRepository.readLastSyncedMemberForTest(
                context, "grp_r11b", "b"
            )
        )
        GroupRepository.mergeOutcomePreservingLocalIntent(
            context, local, "a", outcomeFromCloud = true
        )
        assertEquals(
            9L,
            GroupRepository.readLastSyncedMemberForTest(
                context, "grp_r11b", "b"
            )?.lifetimeTotalCount
        )
    }

    // P3-7: future ledger days survive whole-ledger
    // rewrites in storage, stay out of the display read,
    // and restore from backup into storage too.
    @Test
    fun futureLedgerDays_preservedInStorageExcludedFromDisplay() =
        runBlocking {
            TestAuthSeed.signIn()
            val futureKey = today.plusDays(30).toString()
            GroupRepository.upsertGroupLocally(context, group())
            GroupRepository.adjustMainGroupCount(
                context, "a", "a", "grp_r11b", 7L,
                todayDateKey = futureKey
            ).getOrThrow()
            // A normal tap rewrites the whole ledger JSON —
            // the future day must not be erased by it.
            GroupRepository.adjustMainGroupCount(
                context, "a", "a", "grp_r11b", 1L,
                todayDateKey = todayKey
            ).getOrThrow()
            assertEquals(
                mapOf(todayKey to 1L),
                GroupRepository.readGroupDailyLedgerForGroup(
                    context, "grp_r11b", "a"
                )
            )
            assertEquals(
                mapOf(futureKey to 7L, todayKey to 1L),
                GroupRepository.getGroupDailyLedgerSnapshot(
                    context, "a"
                )["grp_r11b"]
            )

            val restored = GroupRepository
                .restoreGroupDailyLedgerFromBackup(
                    context, "a",
                    mapOf("grp_r11b" to mapOf(futureKey to 9L))
                )
            assertEquals(1, restored)
            assertEquals(
                9L,
                GroupRepository.getGroupDailyLedgerSnapshot(
                    context, "a"
                )["grp_r11b"]?.get(futureKey)
            )
            assertEquals(
                mapOf(todayKey to 1L),
                GroupRepository.readGroupDailyLedgerForGroup(
                    context, "grp_r11b", "a"
                )
            )
        }

    // P3-8: zero-applied add at the 100M cap is a clear
    // failure (no dirty flag), like reduce-zero — Main
    // Durood and custom zikr alike.
    @Test
    fun addAtCap_zeroAppliedIsFailure() = runBlocking {
        val cap = GroupRepository.MAX_GROUP_DAY_COUNT
        GroupRepository.upsertGroupLocally(
            context,
            group(
                members = listOf(
                    member(todayCount = cap, lifetime = cap, weekly = cap)
                )
            )
        )
        val result = GroupRepository.adjustMainGroupCount(
            context, "a", "a", "grp_r11b", 1L, todayDateKey = todayKey
        )
        assertTrue(result.isFailure)
        assertTrue(
            result.exceptionOrNull()?.message
                ?.contains("maximum") == true
        )
        assertFalse(
            "grp_r11b" in GroupRepository.getDirtyGroupSyncIds(
                context, "a"
            )
        )
        assertEquals(
            cap,
            GroupRepository.getGroupById(context, "grp_r11b")
                ?.members?.first()?.todayCount
        )

        GroupRepository.upsertGroupLocally(
            context,
            group(
                id = "grp_r11b_zikr",
                type = GroupType.CUSTOM_ZIKR,
                members = listOf(
                    member(todayCount = cap, lifetime = cap, weekly = cap)
                )
            )
        )
        assertTrue(
            GroupRepository.incrementCustomZikrGroup(
                context, "a", "a", "grp_r11b_zikr", 1L,
                todayDateKey = todayKey
            ).isFailure
        )
        assertFalse(
            "grp_r11b_zikr" in GroupRepository.getDirtyGroupSyncIds(
                context, "a"
            )
        )
    }
}
