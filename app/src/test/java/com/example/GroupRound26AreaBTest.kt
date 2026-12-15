package com.example

import com.example.groups.CopyInviteLinkOutcome
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupRepository
import com.example.groups.InviteLink
import com.example.groups.ShareInviteOutcome
import com.example.notifications.top3FinalRankingStillCurrent
import com.example.notifications.top3FreshRanking
import com.example.ui.screens.extractCopyableInviteLink
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 26 Area B regression tests.
 * 1) Signed-out passed the invite/member fences:
 *    authUidMismatch(null, actor) is false (no DIFFERENT
 *    account), so inviteMembershipValid and the VM's
 *    groupActorStillCurrent let a sign-out landing
 *    mid-share launch the invite over the login screen
 *    (and captured member actions keep running). Both
 *    fences are now the strict actorStillSignedIn; the
 *    pure fence + the share/copy blocked decisions are
 *    pinned here, the wiring is trace-reviewed. Copy
 *    still copies the FULL invite link.
 * 2) Top 3 final fence re-judged only the viewer: a
 *    ranked member removed/renamed, or a count moved
 *    by fresh aggregates, between ranking and notify
 *    posted stale names/counts with the week already
 *    marked fired. The final ranking judge is pinned
 *    here; the in-post revalidate + unmark-on-doubt
 *    wiring is trace-reviewed.
 * Written, not run (per task instruction).
 */
class GroupRound26AreaBTest {

    // 1a) The strict fence: signed-out (null/blank auth
    // uid) never passes, a different account never
    // passes, only the same signed-in actor passes.
    // authUidMismatch keeps its signed-out-is-not-a-
    // mismatch contract for the transient-classification
    // paths — it is simply no longer the invite/member
    // fence.
    @Test
    fun actorFence_signedOutFailsClosed() {
        assertFalse(GroupRepository.actorFenceAllows(null, "a"))
        assertFalse(GroupRepository.actorFenceAllows("", "a"))
        assertFalse(GroupRepository.actorFenceAllows("b", "a"))
        assertFalse(GroupRepository.actorFenceAllows("a", ""))
        assertTrue(GroupRepository.actorFenceAllows("a", "a"))
        // The old fence's hole, pinned as contrast:
        // signed-out is not a mismatch, so judging
        // invite/member actions by it passed signed-out.
        assertFalse(GroupRepository.authUidMismatch(null, "a"))
        assertTrue(GroupRepository.authUidMismatch("b", "a"))
    }

    // 1b) With membership judged invalid (signed-out
    // actor), the share launch blocks and copy blocks;
    // a valid member still shares/copies, and copy is
    // the FULL link, never the bare code.
    @Test
    fun invite_signedOutBlocksShareAndCopyFullLinkKept() {
        assertEquals(
            ShareInviteOutcome.BlockedNotMember,
            GroupRepository.shareLaunchRecheckDecision(
                membershipValid = false,
                currentCode = "ABC234",
                boundCode = "ABC234"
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
            CopyInviteLinkOutcome.Ready,
            GroupRepository.copyClipboardRecheckDecision(
                membershipValid = true,
                currentCode = "ABC234",
                preparedCode = "ABC234"
            )
        )
        assertEquals(
            InviteLink.buildInviteLink("ABC234"),
            extractCopyableInviteLink("ABC234")
        )
        assertTrue(
            extractCopyableInviteLink("ABC234")!!
                .endsWith("/join/ABC234")
        )
    }

    // 2) Final ranking judge: unchanged fresh roster
    // passes; ranked member removed, renamed, count
    // moved by fresh aggregates, an unfetched new
    // member, or a moved createdAt all fail (unmark +
    // retry). A non-ranked zero member leaving does
    // not block the post.
    @Test
    fun top3_finalRankingRevalidatedAtNotify() {
        val now = LocalDate.now()
        val weekStart = now.minusDays(13)
        val weekEnd = weekStart.plusDays(6)
        val dayKey = weekStart.toString()
        fun row(
            uid: String,
            name: String,
            lifetime: Long = 100_000L
        ) = GroupMemberProgress(
            userId = uid,
            displayName = name,
            todayCount = 0L,
            todayDateKey = now.toString(),
            lifetimeTotalCount = lifetime,
            weeklyCount = 100_000L,
            weeklyDateKey = GroupLogic.currentIsoWeekKey(now),
            updatedAtMillis = 100L,
            joinedAtMillis = 0L
        )
        val fetched = mapOf(
            "a" to (0L to mapOf(dayKey to 300L)),
            "b" to (0L to mapOf(dayKey to 200L)),
            "c" to (0L to mapOf(dayKey to 100L)),
            "d" to (0L to emptyMap())
        )
        val roster = listOf(
            row("a", "Amina"), row("b", "Bilal"),
            row("c", "Chand"), row("d", "Danish")
        )
        val ranked = top3FreshRanking(
            freshMembers = roster,
            fetchedDays = fetched,
            groupCreatedAtMillis = 0L,
            weekStart = weekStart,
            weekEnd = weekEnd
        )!!
        assertEquals(
            listOf(
                Triple("a", "Amina", 300L),
                Triple("b", "Bilal", 200L),
                Triple("c", "Chand", 100L)
            ),
            ranked
        )
        fun stillCurrent(
            fresh: List<GroupMemberProgress>,
            createdAt: Long = 0L
        ) = top3FinalRankingStillCurrent(
            ranked = ranked,
            freshMembers = fresh,
            fetchedDays = fetched,
            groupCreatedAtMillis = createdAt,
            weekStart = weekStart,
            weekEnd = weekEnd,
            fetchedGroupCreatedAtMillis = 0L
        )
        // Unchanged roster at notify: post.
        assertTrue(stillCurrent(roster))
        // Non-ranked zero member left: ranking unchanged.
        assertTrue(stillCurrent(roster.dropLast(1)))
        // Ranked member removed since ranking: unmark.
        assertFalse(
            stillCurrent(roster.filterNot { it.userId == "b" })
        )
        // Ranked member renamed since ranking: unmark.
        assertFalse(
            stillCurrent(
                roster.map {
                    if (it.userId == "b") {
                        it.copy(displayName = "Bilal Ahmad")
                    } else {
                        it
                    }
                }
            )
        )
        // Count moved by fresh aggregates (lifetime cap
        // now trims b's closed-week day): unmark.
        assertFalse(
            stillCurrent(
                roster.map {
                    if (it.userId == "b") {
                        it.copy(lifetimeTotalCount = 150L)
                    } else {
                        it
                    }
                }
            )
        )
        // New member joined since the fetch (days never
        // fetched): unprovable, unmark.
        assertFalse(stillCurrent(roster + row("e", "Ehsan")))
        // Group createdAt moved since the fetch: unmark.
        assertFalse(stillCurrent(roster, createdAt = 123L))
    }
}
