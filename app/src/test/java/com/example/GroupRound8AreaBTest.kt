package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.groups.InviteLink
import com.example.ui.screens.hubCreateEnabled
import com.example.ui.screens.hubJoinEnabled
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Round 8 Area B (groups/invite) + Share regression tests.
 * B1 tx classification (success first; the per-attempt flag
 * reset inside each transaction lambda is trace-reviewed),
 * B2 invite-publish pending clear-all, B3 Top3 dirty waits
 * for the periodic run, S3 hub join exact-6 / create stale
 * enable. S1 landing page, S2 sign-in re-peek and S4 share
 * busy guard are UI/page paths covered by trace review.
 */
@RunWith(RobolectricTestRunner::class)
class GroupRound8AreaBTest {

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

    private fun group(id: String = "grp_test") = GroupItem(
        id = id,
        name = "Halqa",
        inviteCode = "ABC234",
        type = GroupType.MAIN_DUROOD,
        creatorUserId = "a",
        ownerUserIds = listOf("a"),
        members = listOf(
            GroupMemberProgress(
                userId = "a",
                displayName = "a",
                todayCount = 0L,
                todayDateKey = "2026-12-15",
                lifetimeTotalCount = 0L,
                weeklyCount = 0L,
                weeklyDateKey = "",
                updatedAtMillis = 1L
            )
        ),
        serverTotalCount = null,
        createdAtMillis = 1_700_000_000_000L,
        updatedAtMillis = 100L
    )

    // B1: a committed write wins over stale classification
    // flags from an aborted transaction attempt.
    @Test
    fun txClassification_successFirst() {
        val written = group()
        val base = group("grp_base")
        assertEquals(
            GroupRepository.OwnerWriteOutcome.Written(written),
            GroupRepository.classifyOwnerWriteOutcome(
                written = written,
                notOwnerInCloud = true,
                cloudBase = base,
                invalidOwnersReason = "stale",
                deniedByServer = true
            )
        )
        assertEquals(
            GroupRepository.OwnerWriteOutcome.NotOwnerInCloud(base),
            GroupRepository.classifyOwnerWriteOutcome(
                written = null,
                notOwnerInCloud = true,
                cloudBase = base,
                invalidOwnersReason = "also set"
            )
        )
        assertEquals(
            GroupRepository.OwnerWriteOutcome.InvalidOwners(base, "bad list"),
            GroupRepository.classifyOwnerWriteOutcome(
                written = null,
                notOwnerInCloud = false,
                cloudBase = base,
                invalidOwnersReason = "bad list"
            )
        )
        assertEquals(
            GroupRepository.OwnerWriteOutcome.Denied,
            GroupRepository.classifyOwnerWriteOutcome(
                written = null,
                notOwnerInCloud = false,
                cloudBase = null,
                deniedByServer = true
            )
        )
        assertEquals(
            GroupRepository.OwnerWriteOutcome.Failed,
            GroupRepository.classifyOwnerWriteOutcome(
                written = null,
                notOwnerInCloud = true,
                cloudBase = null
            )
        )
        assertEquals(
            GroupRepository.GroupDeleteOutcome.Deleted,
            GroupRepository.classifyGroupDeleteOutcome(
                deleted = true,
                notOwner = base,
                notSole = base,
                deniedByServer = true
            )
        )
        assertEquals(
            GroupRepository.GroupDeleteOutcome.NotSoleMember(base),
            GroupRepository.classifyGroupDeleteOutcome(
                deleted = false,
                notOwner = null,
                notSole = base
            )
        )
        assertEquals(
            GroupRepository.MemberRemoveOutcome.Removed,
            GroupRepository.classifyMemberRemoveOutcome(
                succeeded = true,
                notOwner = base,
                deniedByServer = true
            )
        )
        assertEquals(
            GroupRepository.MemberRemoveOutcome.NotOwnerInCloud(base),
            GroupRepository.classifyMemberRemoveOutcome(
                succeeded = false,
                notOwner = base
            )
        )
    }

    // B2: publishing clears every creator's entry (current,
    // previous, legacy bare) for that group only.
    @Test
    fun invitePublishPending_clearAllCreatorEntries() {
        val entries = setOf(
            "grp_1|creatorNew",
            "grp_1|creatorOld",
            "grp_1",
            "grp_12|creatorNew",
            "grp_2|creatorOld"
        )
        assertEquals(
            setOf("grp_12|creatorNew", "grp_2|creatorOld"),
            GroupRepository.remainingPendingInvitePublishEntries(entries, "grp_1")
        )
        assertEquals(
            entries,
            GroupRepository.remainingPendingInvitePublishEntries(entries, "grp_none")
        )
    }

    // B3: a dirty-only group is excluded from ranking but
    // does NOT warrant an immediate retry; a pending-join
    // group still does. Another account's dirty taps count
    // for exclusion (any-user) and still wait for periodic.
    @Test
    fun top3Dirty_periodicNotImmediateRetry() {
        val prefs = context.getSharedPreferences(
            "one_crore_groups_store_prefs", Context.MODE_PRIVATE
        )
        prefs.edit()
            .putStringSet(
                "dirty_group_sync_ids",
                setOf("grp_dirty|userA", "grp_other|userB", "grp_both|userA")
            )
            .putStringSet(
                "pending_join_sync_ids",
                setOf("grp_join|userA", "grp_both|userA")
            )
            .commit()
        val excluded = GroupRepository
            .top3ExcludedPendingGroupIds(context, "userA")
        assertTrue("grp_dirty" in excluded)
        assertTrue("grp_other" in excluded)
        assertTrue("grp_join" in excluded)
        assertTrue("grp_both" in excluded)
        val immediate = GroupRepository
            .top3ImmediateRetryExcludedGroupIds(context, "userA")
        assertFalse("grp_dirty" in immediate)
        assertFalse("grp_other" in immediate)
        assertTrue("grp_join" in immediate)
        // Dirty AND pending-join: the join still retries now.
        assertTrue("grp_both" in immediate)
    }

    // S3: hub Join enables for exactly six code characters
    // (bare, pasted link, share message), never fragments.
    @Test
    fun hubJoin_exactlySix() {
        assertTrue(hubJoinEnabled("ABC234", isJoiningGroup = false))
        assertTrue(hubJoinEnabled("abc234", isJoiningGroup = false))
        assertFalse(hubJoinEnabled("ABC23", isJoiningGroup = false))
        assertFalse(hubJoinEnabled("ABC2", isJoiningGroup = false))
        assertFalse(hubJoinEnabled("ABC2345", isJoiningGroup = false))
        assertFalse(hubJoinEnabled("", isJoiningGroup = false))
        assertFalse(hubJoinEnabled("ABC234", isJoiningGroup = true))
        assertTrue(
            hubJoinEnabled(
                InviteLink.buildInviteLink("ABC234"),
                isJoiningGroup = false
            )
        )
        assertTrue(
            hubJoinEnabled(
                "Halqa\nJoin: ${InviteLink.buildInviteLink("ABC234")}\n" +
                    "Invite Code: ABC234",
                isJoiningGroup = false
            )
        )
    }

    // S3: Create is never disabled by a possibly stale slot
    // count; the repository rechecks max-5 in the cloud.
    @Test
    fun hubCreate_staleSlotCountStillEnabled() {
        assertTrue(hubCreateEnabled(0))
        assertTrue(hubCreateEnabled(GroupLogic.MAX_GROUPS_PER_USER))
        assertTrue(hubCreateEnabled(GroupLogic.MAX_GROUPS_PER_USER + 3))
    }
}
