package com.example

import com.example.groups.CopyInviteLinkOutcome
import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.groups.InviteLink
import com.example.groups.ShareInviteOutcome
import com.example.groups.freshMemberHistoryDays
import com.example.groups.memberHistoryRosterValid
import com.example.notifications.top3FreshPostGroup
import com.example.ui.screens.extractCopyableInviteLink
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 25 Area B regression tests.
 * 1) Retained member-history state rendered unjudged
 *    (removed member/viewer, deleted/custom group,
 *    switched viewer kept days + stale name); the self
 *    openMemberHistory path had no actor fence. The
 *    fresh-roster render judge is pinned here; the
 *    navigation gate/auto-back/uid key and the VM
 *    actor fences are trace-reviewed.
 * 2) Top 3 pre-mark read raw getGroupById with no type
 *    check, and mark→post had no removal fence. The
 *    fresh getGroupsForUser post judge is pinned; the
 *    in-post revalidate + unmark-on-doubt wiring is
 *    trace-reviewed.
 * 3) Share swallowed chooser failure under
 *    Published/Unpublished and never re-judged
 *    removal/switch at the Main launch; copy had a
 *    prepare→clipboard gap. The launch/clipboard
 *    recheck decisions are pinned; copy-full-link is
 *    pinned unchanged.
 * Written, not run (per task instruction).
 */
class GroupRound25AreaBTest {

    private val today: LocalDate = LocalDate.of(2026, 12, 15)
    private val todayKey: String = today.toString()
    private val yesterdayKey: String = today.minusDays(1).toString()
    private val weekKey: String = GroupLogic.currentIsoWeekKey(today)

    private fun member(
        userId: String,
        lifetime: Long = 0L,
        todayCount: Long = 0L,
        weekly: Long = 0L
    ) = GroupMemberProgress(
        userId = userId,
        displayName = userId,
        todayCount = todayCount,
        todayDateKey = todayKey,
        lifetimeTotalCount = lifetime,
        weeklyCount = weekly,
        weeklyDateKey = weekKey,
        updatedAtMillis = 1_000L,
        joinedAtMillis = 0L
    )

    private fun group(
        members: List<GroupMemberProgress>,
        type: GroupType = GroupType.MAIN_DUROOD,
        id: String = "grp_r25b"
    ) = GroupItem(
        id = id,
        name = "Halqa",
        inviteCode = "ABC234",
        type = type,
        creatorUserId = "a",
        ownerUserIds = listOf("a"),
        members = members,
        createdAtMillis = 0L,
        updatedAtMillis = 1_000L
    )

    // 1) Fresh roster: retained days re-sanitize against
    // fresh caps; removed member/viewer, custom group,
    // blank ids, absent group all display nothing.
    @Test
    fun memberHistory_retainedDaysFreshRosterGate() {
        val fresh = group(
            listOf(
                member("a", lifetime = 100L, todayCount = 10L, weekly = 50L),
                member("b", lifetime = 100L, todayCount = 5L, weekly = 50L)
            )
        )
        val retained = mapOf(todayKey to 999L, yesterdayKey to 999L)
        assertTrue(memberHistoryRosterValid(fresh, "a", "b"))
        assertEquals(
            mapOf(todayKey to 5L, yesterdayKey to 45L),
            freshMemberHistoryDays(fresh, "a", "b", retained, today)
        )
        // Self retained days judge the same way.
        assertEquals(
            mapOf(todayKey to 10L, yesterdayKey to 40L),
            freshMemberHistoryDays(fresh, "a", "a", retained, today)
        )
        // Member removed since the retained load.
        val memberGone = group(listOf(member("a")))
        assertFalse(memberHistoryRosterValid(memberGone, "a", "b"))
        assertNull(
            freshMemberHistoryDays(memberGone, "a", "b", retained, today)
        )
        // Viewer removed / auth switch (viewer off roster).
        assertFalse(memberHistoryRosterValid(fresh, "z", "b"))
        assertNull(freshMemberHistoryDays(fresh, "z", "b", retained, today))
        // Custom-zikr group has no member history.
        val custom = group(
            listOf(member("a"), member("b")),
            type = GroupType.CUSTOM_ZIKR
        )
        assertFalse(memberHistoryRosterValid(custom, "a", "b"))
        assertNull(freshMemberHistoryDays(custom, "a", "b", retained, today))
        // Absent group / blank ids fail closed.
        assertFalse(memberHistoryRosterValid(null, "a", "b"))
        assertNull(freshMemberHistoryDays(null, "a", "b", retained, today))
        assertFalse(memberHistoryRosterValid(fresh, "", "b"))
        assertFalse(memberHistoryRosterValid(fresh, "a", ""))
    }

    // 2) Top 3 post judge: only a fresh MAIN_DUROOD
    // group listing the viewer, not deleted, not
    // pending-excluded, may mark/post.
    @Test
    fun top3_freshPostGroupJudge() {
        val mine = group(listOf(member("a"), member("b")))
        assertEquals(
            mine,
            top3FreshPostGroup(listOf(mine), mine.id, "a", emptySet())
        )
        // Absent from the fresh per-user list (removed /
        // left / deleted-for-user): doubt, unmark.
        assertNull(top3FreshPostGroup(emptyList(), mine.id, "a", emptySet()))
        assertNull(
            top3FreshPostGroup(listOf(mine), "other", "a", emptySet())
        )
        // Type stopped being MAIN_DUROOD.
        val custom = group(
            listOf(member("a")), type = GroupType.CUSTOM_ZIKR
        )
        assertNull(
            top3FreshPostGroup(listOf(custom), custom.id, "a", emptySet())
        )
        // Viewer off the fresh roster.
        assertNull(
            top3FreshPostGroup(listOf(mine), mine.id, "z", emptySet())
        )
        // Deleted-for-user flag / pending exclusion.
        assertNull(
            top3FreshPostGroup(
                listOf(mine), mine.id, "a", emptySet(),
                deletedForUser = true
            )
        )
        assertNull(
            top3FreshPostGroup(
                listOf(mine), mine.id, "a", setOf(mine.id)
            )
        )
        assertNull(top3FreshPostGroup(listOf(mine), mine.id, "", emptySet()))
    }

    // 3a) Share final launch: removal/switch blocks,
    // rotated code blocks, bound code launches; a
    // launch that never happens is LaunchFailed under
    // either publish verdict.
    @Test
    fun share_finalLaunchRecheckAndFailureOutcome() {
        assertNull(
            GroupRepository.shareLaunchRecheckDecision(
                membershipValid = true,
                currentCode = "ABC234",
                boundCode = "ABC234"
            )
        )
        assertEquals(
            ShareInviteOutcome.BlockedNotMember,
            GroupRepository.shareLaunchRecheckDecision(
                membershipValid = false,
                currentCode = "ABC234",
                boundCode = "ABC234"
            )
        )
        assertEquals(
            ShareInviteOutcome.BlockedCollision,
            GroupRepository.shareLaunchRecheckDecision(
                membershipValid = true,
                currentCode = "XYZ789",
                boundCode = "ABC234"
            )
        )
        assertEquals(
            ShareInviteOutcome.Published,
            GroupRepository.shareLaunchFinalOutcome(
                ShareInviteOutcome.Published, launched = true
            )
        )
        assertEquals(
            ShareInviteOutcome.Unpublished,
            GroupRepository.shareLaunchFinalOutcome(
                ShareInviteOutcome.Unpublished, launched = true
            )
        )
        assertEquals(
            ShareInviteOutcome.LaunchFailed,
            GroupRepository.shareLaunchFinalOutcome(
                ShareInviteOutcome.Published, launched = false
            )
        )
        assertEquals(
            ShareInviteOutcome.LaunchFailed,
            GroupRepository.shareLaunchFinalOutcome(
                ShareInviteOutcome.Unpublished, launched = false
            )
        )
    }

    // 3b) Copy prepare→clipboard gap: removal blocks,
    // rotated/padded code copies nothing, exact
    // prepared code copies the FULL link (unchanged).
    @Test
    fun copy_clipboardMomentRecheckFullLinkKept() {
        assertEquals(
            CopyInviteLinkOutcome.Ready,
            GroupRepository.copyClipboardRecheckDecision(
                membershipValid = true,
                currentCode = "ABC234",
                preparedCode = "ABC234"
            )
        )
        assertEquals(
            CopyInviteLinkOutcome.BlockedNotMember,
            GroupRepository.copyClipboardRecheckDecision(
                membershipValid = false,
                currentCode = "ABC234",
                preparedCode = "ABC234"
            )
        )
        assertEquals(
            CopyInviteLinkOutcome.NotReady,
            GroupRepository.copyClipboardRecheckDecision(
                membershipValid = true,
                currentCode = "XYZ789",
                preparedCode = "ABC234"
            )
        )
        assertEquals(
            CopyInviteLinkOutcome.NotReady,
            GroupRepository.copyClipboardRecheckDecision(
                membershipValid = true,
                currentCode = "abc234",
                preparedCode = "abc234"
            )
        )
        // Full invite link, never the bare code.
        assertEquals(
            InviteLink.buildInviteLink("ABC234"),
            extractCopyableInviteLink("ABC234")
        )
        assertTrue(
            extractCopyableInviteLink("ABC234")!!.endsWith("/join/ABC234")
        )
    }
}
