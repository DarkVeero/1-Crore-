package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Round 12 Area B regression tests. Network/transaction
 * paths (stats push NonCancellable end-to-end, mirror
 * transaction merge, chunked delete, landing page) are
 * trace-reviewed / Node-simulated; the pure classifiers,
 * caps and prefs-level fixes are pinned here.
 */
@RunWith(RobolectricTestRunner::class)
class GroupRound12AreaBTest {

    private lateinit var context: Context
    private val today: LocalDate = LocalDate.now()
    private val todayKey: String = today.toString()
    private val weekKey: String = GroupLogic.currentIsoWeekKey(today)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        GroupRepository.resetForTest(context)
    }

    @After
    fun tearDown() {
        GroupRepository.resetForTest(context)
    }

    private fun member(
        userId: String = "a",
        todayCount: Long = 0L,
        lifetime: Long = 0L,
        weekly: Long = 0L,
        todayDateKey: String = todayKey,
        weeklyDateKey: String = weekKey
    ) = GroupMemberProgress(
        userId = userId,
        displayName = userId,
        todayCount = todayCount,
        todayDateKey = todayDateKey,
        lifetimeTotalCount = lifetime,
        weeklyCount = weekly,
        weeklyDateKey = weeklyDateKey,
        updatedAtMillis = 100L
    )

    private fun group(
        id: String = "grp_r12b",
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

    // P2-1, superseded by Round 13 P1: at-or-beyond is
    // NOT proof (direction-blind: reductions and foreign
    // deltas falsely "landed"). Only the push stamp or an
    // exact counted-field match proves the commit.
    @Test
    fun statsPushDeltaIncluded_stampOrExactOnly() {
        val attempted = member(
            todayCount = 501L, lifetime = 1501L, weekly = 501L
        ).copy(statsPushStamps = listOf("stamp-1"))
        // Exact match proves it.
        assertTrue(
            GroupRepository.statsPushDeltaAlreadyIncluded(
                attempted, attempted
            )
        )
        // Beyond WITH our stamp: another device pushed past
        // our landed commit — proven.
        assertTrue(
            GroupRepository.statsPushDeltaAlreadyIncluded(
                attempted.copy(
                    todayCount = 600L,
                    lifetimeTotalCount = 1600L,
                    weeklyCount = 600L
                ),
                attempted
            )
        )
        // Beyond WITHOUT our stamp: foreign delta, not proof.
        assertFalse(
            GroupRepository.statsPushDeltaAlreadyIncluded(
                attempted.copy(
                    todayCount = 600L,
                    lifetimeTotalCount = 1600L,
                    weeklyCount = 600L,
                    statsPushStamps = listOf("foreign")
                ),
                attempted
            )
        )
        // Reduction: unchanged server above the attempted
        // value is NOT a landed reduction.
        val reduction = member(
            todayCount = 400L, lifetime = 900L, weekly = 400L
        ).copy(statsPushStamps = listOf("stamp-r"))
        assertFalse(
            GroupRepository.statsPushDeltaAlreadyIncluded(
                reduction.copy(
                    todayCount = 500L,
                    lifetimeTotalCount = 1000L,
                    weeklyCount = 500L,
                    statsPushStamps = emptyList()
                ),
                reduction
            )
        )
        assertFalse(
            GroupRepository.statsPushDeltaAlreadyIncluded(
                null, attempted
            )
        )
    }

    // P2-3: runCatchingCancellable never swallows
    // cancellation; ordinary failures still soft-fail.
    @Test
    fun runCatchingCancellable_rethrowsCancellation() = runBlocking {
        try {
            GroupRepository.runCatchingCancellable {
                throw CancellationException("cancelled")
            }
            fail("cancellation must propagate")
        } catch (expected: CancellationException) {
            // expected
        }
        val soft = GroupRepository.runCatchingCancellable {
            throw IllegalStateException("boom")
        }
        assertTrue(soft.isFailure)
        assertEquals(
            7,
            GroupRepository.runCatchingCancellable { 7 }.getOrThrow()
        )
    }

    // P2-3: account mismatch is only a different signed-in
    // account; signed-out is not a mismatch.
    @Test
    fun authUidMismatch_onlyDifferentAccount() {
        assertTrue(GroupRepository.authUidMismatch("b", "a"))
        assertFalse(GroupRepository.authUidMismatch("a", "a"))
        assertFalse(GroupRepository.authUidMismatch(null, "a"))
        assertFalse(GroupRepository.authUidMismatch("", "a"))
        assertFalse(GroupRepository.authUidMismatch("b", ""))
    }

    // P2-4: any account's pending op excludes Top 3;
    // immediate retry only for current-account ops.
    @Test
    fun top3_anyAccountExcludes_currentOnlyRetries() {
        val prefs = context.getSharedPreferences(
            "one_crore_groups_store_prefs", Context.MODE_PRIVATE
        )
        prefs.edit()
            .putStringSet(
                "pending_join_sync_ids", setOf("grp_other_join|userB")
            )
            .putStringSet(
                "pending_mirror_sync_ids", setOf("grp_other_mirror|userB")
            )
            .putStringSet(
                "pending_delete_sync_ids", setOf("grp_other_delete|userB")
            )
            .putStringSet(
                "pending_create_sync_ids", setOf("grp_own_create|userA")
            )
            .putStringSet(
                "pending_leave_sync_ids", setOf("grp_other_leave|userB")
            )
            .putStringSet(
                "pending_owner_remove_sync_ids",
                setOf("grp_other_removal|userB|userC")
            )
            .commit()
        val excluded = GroupRepository
            .top3ExcludedPendingGroupIds(context, "userA")
        for (id in listOf(
            "grp_other_join", "grp_other_mirror", "grp_other_delete",
            "grp_own_create", "grp_other_leave", "grp_other_removal"
        )) {
            assertTrue("$id excluded", id in excluded)
        }
        val immediate = GroupRepository
            .top3ImmediateRetryExcludedGroupIds(context, "userA")
        assertEquals(setOf("grp_own_create"), immediate)
    }

    // P3-1: query parity — code not first resolves,
    // /extra tail rejects, duplicate rejects, and the
    // label/link compete on position.
    @Test
    fun extractInviteCode_queryParityAndPosition() {
        val host =
            "https://gen-lang-client-0318050933.firebaseapp.com"
        assertEquals(
            "ABC234",
            GroupLogic.extractInviteCodeInput(
                "$host/join?x=1&code=ABC234"
            )
        )
        assertEquals(
            "ABC234",
            GroupLogic.extractInviteCodeInput(
                "$host/join?code=ABC234&x=1"
            )
        )
        assertFalse(
            GroupLogic.extractInviteCodeInput(
                "$host/join?code=ABC234/extra"
            ) == "ABC234"
        )
        val duplicate = GroupLogic.extractInviteCodeInput(
            "$host/join?x=1&code=ABC234&code=XYZ789"
        )
        assertFalse(duplicate == "ABC234" || duplicate == "XYZ789")
        // Label after a link wins; link after a label wins.
        assertEquals(
            "XYZ789",
            GroupLogic.extractInviteCodeInput(
                "Join: $host/join/ABC234\nInvite Code: XYZ789"
            )
        )
        assertEquals(
            "XYZ789",
            GroupLogic.extractInviteCodeInput(
                "Invite Code: ABC234\nJoin: $host/join/XYZ789"
            )
        )
    }

    // P3-4: ledger cap newest-first; future days never
    // crowd out real history.
    @Test
    fun capLedgerDays_newestFirstFutureSeparate() {
        val days = mutableMapOf<String, Long>()
        // 4001 past days ending today + 10 future days.
        for (i in 0..4000) {
            days[today.minusDays(i.toLong()).toString()] = 1L
        }
        for (i in 1..10) {
            days[today.plusDays(i.toLong()).toString()] = 2L
        }
        val capped = GroupRepository.capLedgerDays(days, todayKey)
        assertTrue(todayKey in capped)
        assertTrue(today.minusDays(3999).toString() in capped)
        assertFalse(today.minusDays(4000).toString() in capped)
        assertTrue(today.plusDays(10).toString() in capped)
        assertEquals(4010, capped.size)
    }

    // P3-4: a future-dated tap sets the mirror owed.
    @Test
    fun futureTap_setsMirrorOwed() = runBlocking {
        GroupRepository.upsertGroupLocally(context, group())
        GroupRepository.adjustMainGroupCount(
            context, "a", "a", "grp_r12b", 7L,
            todayDateKey = today.plusDays(3).toString()
        ).getOrThrow()
        assertTrue(
            GroupRepository.getPendingMirrorSyncIdsForTest(context)
                .any { it.startsWith("grp_r12b") }
        )
        assertTrue(
            GroupRepository.hasFutureLedgerDays(
                context, "grp_r12b", "a", todayKey
            )
        )
    }

    // P3-5: lifetime headroom bounds the delta; a partial
    // add is reported with the applied amount.
    @Test
    fun lifetimeCap_boundsDelta_partialReported() = runBlocking {
        val cap = GroupRepository.MAX_GROUP_LIFETIME_COUNT
        assertEquals(
            5L,
            GroupRepository.cappedGroupCountDelta(
                100L, listOf(0L), lifetimeTotalCount = cap - 5L
            )
        )
        assertEquals(
            0L,
            GroupRepository.cappedGroupCountDelta(
                100L, listOf(0L), lifetimeTotalCount = cap
            )
        )
        GroupRepository.upsertGroupLocally(
            context,
            group(
                members = listOf(
                    member(todayCount = 0L, lifetime = cap - 5L, weekly = 0L)
                )
            )
        )
        val result = GroupRepository.adjustMainGroupCount(
            context, "a", "a", "grp_r12b", 100L,
            todayDateKey = todayKey
        )
        assertTrue(result.isFailure)
        val partial = result.exceptionOrNull()
            as GroupRepository.PartialGroupCountException
        assertEquals(5L, partial.appliedDelta)
        assertEquals(100L, partial.requestedDelta)
        // The applied part landed and is dirty-flagged.
        assertEquals(
            cap,
            GroupRepository.getGroupById(context, "grp_r12b")
                ?.members?.first()?.lifetimeTotalCount
        )
        assertTrue(
            "grp_r12b" in GroupRepository.getDirtyGroupSyncIds(
                context, "a"
            )
        )
    }

    // P3-6: malformed ids filtered; history cleanup chunks.
    @Test
    fun deleteHistory_validIdsAndChunks() {
        assertEquals(
            listOf("a", "b", "actor"),
            GroupRepository.deleteHistoryUserIds(
                persistedMemberUserIds =
                    listOf("a", "bad/id", "", "x".repeat(129)),
                cloudMemberUserIds = listOf("b", "a", "dot.name"),
                actorUserId = "actor"
            )
        )
        assertFalse(GroupRepository.isValidFirestoreId("a/b"))
        assertFalse(GroupRepository.isValidFirestoreId(".."))
        assertTrue(GroupRepository.isValidFirestoreId("grp_ABC-123"))
        val all = (1..1000).map { "user$it" }
        val first = GroupRepository.nextDeleteHistoryChunk(
            all, emptySet()
        )
        assertEquals(
            GroupRepository.DELETE_HISTORY_CHUNK_SIZE, first.size
        )
        val second = GroupRepository.nextDeleteHistoryChunk(
            all, first.toSet()
        )
        assertEquals(
            GroupRepository.DELETE_HISTORY_CHUNK_SIZE, second.size
        )
        val third = GroupRepository.nextDeleteHistoryChunk(
            all, (first + second).toSet()
        )
        assertEquals(200, third.size)
    }

    // P3-7: legacy bare dirty with no registry group is
    // pruned (Top 3 no longer excludes it forever); a bare
    // entry for a live group stays.
    @Test
    fun legacyBareDirty_deadGroupPruned() {
        GroupRepository.upsertGroupLocally(context, group())
        val prefs = context.getSharedPreferences(
            "one_crore_groups_store_prefs", Context.MODE_PRIVATE
        )
        prefs.edit()
            .putStringSet(
                "dirty_group_sync_ids",
                setOf("grp_gone", "grp_r12b")
            )
            .commit()
        val excluded = GroupRepository
            .top3ExcludedPendingGroupIds(context, "a")
        assertFalse("grp_gone" in excluded)
        assertTrue("grp_r12b" in excluded)
        assertEquals(
            setOf("grp_r12b"),
            prefs.getStringSet("dirty_group_sync_ids", emptySet())
        )
    }
}
