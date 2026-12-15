package com.example

import com.example.groups.CopyInviteLinkOutcome
import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.groups.InvitePublishBoundStep
import com.example.groups.InvitePublishVerdict
import com.example.groups.ShareInviteOutcome
import com.example.groups.freshOtherMemberHistoryDays
import com.example.ui.screens.extractCopyableInviteLink
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Round 23 Area B regression tests. F1: a copy/share
 * publish verdict is bound to the code it proved/
 * attempted — a current code Y that replaced X during
 * the publish is republished for its own verdict
 * (bounded), never handed out under the X verdict.
 * F2: another member's fetched history is judged
 * against the fresh group/member re-read after the
 * fetch; a removed viewer/member displays nothing.
 * The publish transactions and the fetch itself are
 * trace-reviewed; their pure bound/roster decisions
 * are pinned here. Written, not run (per task
 * instruction).
 */
class GroupRound23AreaBTest {

    private val today: LocalDate = LocalDate.of(2026, 12, 15)
    private val todayKey: String = today.toString()
    private val yesterdayKey: String = today.minusDays(1).toString()
    private val weekKey: String = GroupLogic.currentIsoWeekKey(today)

    private fun verdict(
        outcome: ShareInviteOutcome,
        boundCode: String
    ) = InvitePublishVerdict(outcome, boundCode)

    // F1 copy: Published X copies X only while current
    // still IS X; the copied full link is X's link.
    @Test
    fun copy_publishedVerdictBoundToProvenCode() {
        val published = verdict(ShareInviteOutcome.Published, "ABC234")
        assertEquals(
            InvitePublishBoundStep.UseVerdict,
            GroupRepository.copyInvitePublishBoundStep(
                "ABC234", published, publishAttempts = 1
            )
        )
        assertEquals(
            CopyInviteLinkOutcome.Ready,
            GroupRepository.copyInviteLinkBoundOutcome(
                "ABC234", published
            )
        )
        // Owner order kept: copy = the FULL link of the
        // proven code, never the bare code.
        assertEquals(
            "https://gen-lang-client-0318050933.firebaseapp.com/join/ABC234",
            extractCopyableInviteLink(published.boundCode)
        )
    }

    // F1 copy: publish proved X, current is now Y —
    // Y is unproven, so republish Y (bounded); still
    // mismatched after the bound, copy nothing.
    @Test
    fun copy_currentChanged_republishThenNotReady() {
        val published = verdict(ShareInviteOutcome.Published, "ABC234")
        assertEquals(
            InvitePublishBoundStep.RepublishCurrent,
            GroupRepository.copyInvitePublishBoundStep(
                "XYZ789", published, publishAttempts = 1
            )
        )
        assertEquals(
            InvitePublishBoundStep.RepublishCurrent,
            GroupRepository.copyInvitePublishBoundStep(
                "XYZ789", published, publishAttempts = 2
            )
        )
        assertEquals(
            InvitePublishBoundStep.UseVerdict,
            GroupRepository.copyInvitePublishBoundStep(
                "XYZ789", published,
                publishAttempts =
                    GroupRepository.MAX_BOUND_INVITE_PUBLISH_ATTEMPTS
            )
        )
        assertEquals(
            CopyInviteLinkOutcome.NotReady,
            GroupRepository.copyInviteLinkBoundOutcome(
                "XYZ789", published
            )
        )
    }

    // F1 copy: a stored form that only normalizes to
    // the proven code keeps the exact-only verdict —
    // no republish loop over the same normalized code.
    @Test
    fun copy_normalizedOnlyMatch_blockedInvalidNoRepublish() {
        val published = verdict(ShareInviteOutcome.Published, "ABC234")
        for (current in listOf("abc234", "ABC-234", " ABC234 ")) {
            assertEquals(
                InvitePublishBoundStep.UseVerdict,
                GroupRepository.copyInvitePublishBoundStep(
                    current, published, publishAttempts = 1
                )
            )
            assertEquals(
                CopyInviteLinkOutcome.BlockedInvalidCode,
                GroupRepository.copyInviteLinkBoundOutcome(
                    current, published
                )
            )
        }
    }

    // F1 copy: non-Published verdicts copy nothing
    // whatever the current code became.
    @Test
    fun copy_unpublishedOrBlocked_copiesNothing() {
        assertEquals(
            InvitePublishBoundStep.UseVerdict,
            GroupRepository.copyInvitePublishBoundStep(
                "XYZ789",
                verdict(ShareInviteOutcome.Unpublished, "ABC234"),
                publishAttempts = 1
            )
        )
        assertEquals(
            CopyInviteLinkOutcome.NotReady,
            GroupRepository.copyInviteLinkBoundOutcome(
                "XYZ789",
                verdict(ShareInviteOutcome.Unpublished, "ABC234")
            )
        )
        assertEquals(
            CopyInviteLinkOutcome.BlockedCollision,
            GroupRepository.copyInviteLinkBoundOutcome(
                "XYZ789",
                verdict(ShareInviteOutcome.BlockedCollision, "ABC234")
            )
        )
        assertEquals(
            CopyInviteLinkOutcome.BlockedNotMember,
            GroupRepository.copyInviteLinkBoundOutcome(
                "ABC234",
                verdict(ShareInviteOutcome.BlockedNotMember, "ABC234")
            )
        )
    }

    // F1 share: Published X with current Y republishes
    // Y; exhausted, the share blocks — Y may be another
    // group's colliding code.
    @Test
    fun share_publishedCurrentChanged_republishThenBlock() {
        val published = verdict(ShareInviteOutcome.Published, "ABC234")
        assertEquals(
            InvitePublishBoundStep.RepublishCurrent,
            GroupRepository.shareInvitePublishBoundStep(
                "XYZ789", published, publishAttempts = 1
            )
        )
        assertEquals(
            InvitePublishBoundStep.UseVerdict,
            GroupRepository.shareInvitePublishBoundStep(
                "XYZ789", published,
                publishAttempts =
                    GroupRepository.MAX_BOUND_INVITE_PUBLISH_ATTEMPTS
            )
        )
        assertEquals(
            ShareInviteOutcome.BlockedCollision,
            GroupRepository.shareInviteBoundOutcome(
                "XYZ789", published
            )
        )
        assertEquals(
            ShareInviteOutcome.Published,
            GroupRepository.shareInviteBoundOutcome(
                "ABC234", published
            )
        )
    }

    // F1 share: the Unpublished warn-and-share verdict
    // is bound too — Y never warn-shares under X's
    // verdict; it is republished, then blocked.
    @Test
    fun share_unpublishedCurrentChanged_republishThenBlock() {
        val unpublished =
            verdict(ShareInviteOutcome.Unpublished, "ABC234")
        assertEquals(
            InvitePublishBoundStep.RepublishCurrent,
            GroupRepository.shareInvitePublishBoundStep(
                "XYZ789", unpublished, publishAttempts = 1
            )
        )
        assertEquals(
            ShareInviteOutcome.BlockedCollision,
            GroupRepository.shareInviteBoundOutcome(
                "XYZ789", unpublished
            )
        )
        // Same code: warn-and-share stands.
        assertEquals(
            InvitePublishBoundStep.UseVerdict,
            GroupRepository.shareInvitePublishBoundStep(
                "ABC234", unpublished, publishAttempts = 1
            )
        )
        assertEquals(
            ShareInviteOutcome.Unpublished,
            GroupRepository.shareInviteBoundOutcome(
                "ABC234", unpublished
            )
        )
    }

    // F1 share: a stored form normalizing to the bound
    // code shares the BOUND code (message carries it);
    // a legacy invalid code just attempted settles
    // BlockedInvalidCode without a republish loop,
    // while a different current code is republished
    // so the heal can judge it.
    @Test
    fun share_normalizedMatchAndLegacyBound() {
        val published = verdict(ShareInviteOutcome.Published, "ABC234")
        assertEquals(
            InvitePublishBoundStep.UseVerdict,
            GroupRepository.shareInvitePublishBoundStep(
                "abc234", published, publishAttempts = 1
            )
        )
        assertEquals(
            ShareInviteOutcome.Published,
            GroupRepository.shareInviteBoundOutcome(
                "abc234", published
            )
        )
        val legacy = verdict(ShareInviteOutcome.Unpublished, "ABC23")
        assertEquals(
            InvitePublishBoundStep.UseVerdict,
            GroupRepository.shareInvitePublishBoundStep(
                "ABC23", legacy, publishAttempts = 1
            )
        )
        assertEquals(
            ShareInviteOutcome.BlockedInvalidCode,
            GroupRepository.shareInviteBoundOutcome("ABC23", legacy)
        )
        assertEquals(
            InvitePublishBoundStep.RepublishCurrent,
            GroupRepository.shareInvitePublishBoundStep(
                "XYZ789", legacy, publishAttempts = 1
            )
        )
        // Blocked verdicts pass through untouched.
        assertEquals(
            ShareInviteOutcome.BlockedCollision,
            GroupRepository.shareInviteBoundOutcome(
                "XYZ789",
                verdict(ShareInviteOutcome.BlockedCollision, "ABC234")
            )
        )
    }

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
        createdAtMillis: Long = 0L
    ) = GroupItem(
        id = "grp_r23b",
        name = "Halqa",
        inviteCode = "ABC234",
        type = GroupType.MAIN_DUROOD,
        creatorUserId = "a",
        ownerUserIds = listOf("a"),
        members = members,
        createdAtMillis = createdAtMillis,
        updatedAtMillis = 1_000L
    )

    // F2: fresh roster present — days sanitize against
    // the FRESH member aggregates (today/week caps).
    @Test
    fun otherHistory_freshRoster_sanitizesFresh() {
        val fresh = group(
            listOf(
                member("a"),
                member(
                    "b", lifetime = 100L, todayCount = 10L,
                    weekly = 50L
                )
            )
        )
        assertEquals(
            mapOf(todayKey to 10L, yesterdayKey to 40L),
            freshOtherMemberHistoryDays(
                fresh, "a", "b",
                mapOf(todayKey to 999L, yesterdayKey to 999L),
                today
            )
        )
        // Aggregates that moved UP during the fetch are
        // the caps: a stale captured row (today 10)
        // would have cut today's legit 30.
        val moved = group(
            listOf(
                member("a"),
                member(
                    "b", lifetime = 100L, todayCount = 30L,
                    weekly = 100L
                )
            )
        )
        assertEquals(
            mapOf(todayKey to 30L),
            freshOtherMemberHistoryDays(
                moved, "a", "b", mapOf(todayKey to 30L), today
            )
        )
    }

    // F2: member removed / viewer removed / no fresh
    // group during the fetch — display nothing.
    @Test
    fun otherHistory_removedRoster_displaysNothing() {
        val docDays = mapOf(todayKey to 5L)
        assertNull(
            freshOtherMemberHistoryDays(
                group(listOf(member("a"))), "a", "b", docDays, today
            )
        )
        assertNull(
            freshOtherMemberHistoryDays(
                group(
                    listOf(
                        member(
                            "b", lifetime = 100L, todayCount = 10L,
                            weekly = 50L
                        )
                    )
                ),
                "a", "b", docDays, today
            )
        )
        assertNull(
            freshOtherMemberHistoryDays(null, "a", "b", docDays, today)
        )
    }

    // F2: pre-join days drop on the FRESH join date.
    @Test
    fun otherHistory_freshJoinDateFilters() {
        val joined = today.minusDays(1)
            .atStartOfDay(ZoneId.systemDefault())
            .toInstant().toEpochMilli()
        val fresh = group(
            listOf(
                member("a"),
                member(
                    "b", lifetime = 1_000L, todayCount = 100L,
                    weekly = 1_000L, joinedAtMillis = joined
                )
            )
        )
        assertEquals(
            mapOf(yesterdayKey to 5L, todayKey to 5L),
            freshOtherMemberHistoryDays(
                fresh, "a", "b",
                mapOf(
                    today.minusDays(2).toString() to 5L,
                    yesterdayKey to 5L,
                    todayKey to 5L
                ),
                today
            )
        )
    }
}
