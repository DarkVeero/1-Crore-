package com.example

import com.example.groups.GroupItem
import com.example.groups.GroupJoinException
import com.example.groups.GroupJoinFailureKind
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.groups.InviteLink
import com.example.groups.isHandledInviteActive
import com.example.groups.isInviteCodeForJoinedGroup
import com.example.groups.prunedHandledInviteEntries
import com.example.groups.shouldClearPendingInvite
import com.example.notifications.top3EligibleGroups
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InviteLinkTest {

    @Test
    fun buildInviteLink_usesFirebaseHostAndNormalizedCode() {
        assertEquals(
            "https://gen-lang-client-0318050933.firebaseapp.com/join/GV2HH8",
            InviteLink.buildInviteLink(" gv2-hh8 ")
        )
    }

    @Test
    fun extractCodeFromUri_httpsJoinLink() {
        assertEquals(
            "GV2HH8",
            InviteLink.extractCodeFromUri(
                "https://gen-lang-client-0318050933.firebaseapp.com/join/GV2HH8"
            )
        )
        assertEquals(
            "7UXRWG",
            InviteLink.extractCodeFromUri(
                "https://gen-lang-client-0318050933.firebaseapp.com/join/7uxrwg?x=1"
            )
        )
    }

    @Test
    fun extractCodeFromUri_customScheme() {
        assertEquals("GV2HH8", InviteLink.extractCodeFromUri("onecrore://join/GV2HH8"))
    }

    @Test
    fun extractCodeFromUri_rejectsAuthAndForeignLinks() {
        // Email verification links must never be treated as invites.
        assertNull(
            InviteLink.extractCodeFromUri(
                "https://gen-lang-client-0318050933.firebaseapp.com/verify-email?oobCode=abc123"
            )
        )
        assertNull(
            InviteLink.extractCodeFromUri(
                "https://gen-lang-client-0318050933.firebaseapp.com/__/auth/action?mode=verifyEmail&oobCode=abc123"
            )
        )
        assertNull(InviteLink.extractCodeFromUri("https://example.com/join/GV2HH8"))
        assertNull(InviteLink.extractCodeFromUri(null))
        assertNull(InviteLink.extractCodeFromUri(""))
        assertNull(
            InviteLink.extractCodeFromUri(
                "https://gen-lang-client-0318050933.firebaseapp.com/join/"
            )
        )
    }

    @Test
    fun extractCodeFromClipboardText_linkOrBareCodeOnly() {
        assertEquals(
            "GV2HH8",
            InviteLink.extractCodeFromClipboardText(
                "https://gen-lang-client-0318050933.firebaseapp.com/join/GV2HH8"
            )
        )
        assertEquals("GV2HH8", InviteLink.extractCodeFromClipboardText("GV2HH8"))
        // Random clipboard text never matches.
        assertNull(InviteLink.extractCodeFromClipboardText("Assalamualaikum bhai, kal milte hain"))
        assertNull(InviteLink.extractCodeFromClipboardText("12345678901"))
        assertNull(InviteLink.extractCodeFromClipboardText(null))
    }

    @Test
    fun shouldClearPendingInvite_onlySuccessOrDefinitiveInvalid() {
        assertTrue(shouldClearPendingInvite(null))
        assertTrue(
            shouldClearPendingInvite(
                GroupJoinException(GroupJoinFailureKind.INVALID_CODE, "Invalid code")
            )
        )
        // Transient / limit failures keep the persisted invite so the
        // next cold start can retry the join.
        assertFalse(
            shouldClearPendingInvite(
                GroupJoinException(GroupJoinFailureKind.TRANSIENT, "Check internet")
            )
        )
        assertFalse(
            shouldClearPendingInvite(
                GroupJoinException(GroupJoinFailureKind.GROUP_LIMIT, "At most 5 groups")
            )
        )
        assertFalse(shouldClearPendingInvite(IllegalStateException("boom")))
    }

    @Test
    fun joinMemberPayload_preservesWeeklyDateKeyAndCounts() {
        val existing = GroupMemberProgress(
            userId = "u1", displayName = "Old",
            todayCount = 7L, todayDateKey = "2026-12-15",
            lifetimeTotalCount = 100L,
            weeklyCount = 25L, weeklyDateKey = "2026-W51",
            updatedAtMillis = 10L
        )
        val payload = GroupRepository.joinMemberPayload(
            existingMember = existing, userId = "u1", displayName = "New",
            todayDateKey = "2026-12-15", currentWeekKey = "2026-W51",
            nowMillis = 20L
        )
        assertEquals("2026-W51", payload.weeklyDateKey)
        assertEquals(25L, payload.weeklyCount)
        assertEquals(100L, payload.lifetimeTotalCount)
        // A genuinely new member starts at 0 in the current week.
        val fresh = GroupRepository.joinMemberPayload(
            existingMember = null, userId = "u2", displayName = "Fresh",
            todayDateKey = "2026-12-15", currentWeekKey = "2026-W51",
            nowMillis = 20L
        )
        assertEquals("2026-W51", fresh.weeklyDateKey)
        assertEquals(0L, fresh.weeklyCount)
        assertEquals(0L, fresh.lifetimeTotalCount)
    }

    @Test
    fun validateProposedOwners_rejectsInvalidListsAgainstCloudBase() {
        fun member(uid: String) = GroupMemberProgress(
            userId = uid, displayName = uid, todayCount = 0L,
            todayDateKey = "2026-12-15", lifetimeTotalCount = 0L
        )
        val base = GroupItem(
            id = "grp_owners", name = "Owners", inviteCode = "OWN123",
            type = GroupType.MAIN_DUROOD, creatorUserId = "u1",
            ownerUserIds = listOf("u1"),
            members = listOf(member("u1"), member("u2"), member("u3"))
        )
        assertNull(GroupRepository.validateProposedOwners(base, listOf("u1", "u2"), "u1"))
        // Caller no longer an owner in the cloud base.
        assertTrue(GroupRepository.validateProposedOwners(base, listOf("u2"), "u2") != null)
        // Empty, duplicates, non-member, over the cap.
        assertTrue(GroupRepository.validateProposedOwners(base, emptyList(), "u1") != null)
        assertTrue(GroupRepository.validateProposedOwners(base, listOf("u1", "u1"), "u1") != null)
        assertTrue(GroupRepository.validateProposedOwners(base, listOf("u1", "ghost"), "u1") != null)
        val manyMembers = base.copy(
            members = (1..7).map { member("u$it") }
        )
        assertTrue(
            GroupRepository.validateProposedOwners(
                manyMembers, (1..6).map { "u$it" }, "u1"
            ) != null
        )
    }

    @Test
    fun top3EligibleGroups_onlyMemberDuroodGroups() {
        fun member(uid: String) = GroupMemberProgress(
            userId = uid, displayName = uid, todayCount = 0L,
            todayDateKey = "2026-12-15", lifetimeTotalCount = 0L
        )
        fun group(id: String, type: GroupType, members: List<GroupMemberProgress>) = GroupItem(
            id = id, name = id, inviteCode = "CODE$id", type = type,
            creatorUserId = "u1", ownerUserIds = listOf("u1"), members = members
        )
        val mine = group("1", GroupType.MAIN_DUROOD, listOf(member("u1"), member("u2")))
        val foreign = group("2", GroupType.MAIN_DUROOD, listOf(member("u2")))
        val zikr = group("3", GroupType.CUSTOM_ZIKR, listOf(member("u1")))
        assertEquals(
            listOf(mine),
            top3EligibleGroups(listOf(mine, foreign, zikr), "u1")
        )
    }

    @Test
    fun effectiveTargetCount_hubAndDetailShareWeeklyBasis() {
        val member = GroupMemberProgress(
            userId = "u1", displayName = "Ahmad", todayCount = 0L,
            todayDateKey = "2026-12-15", lifetimeTotalCount = 11L
        )
        val group = GroupItem(
            id = "grp_basis", name = "Basis", inviteCode = "BAS123",
            type = GroupType.MAIN_DUROOD, targetCount = 10_000_000L,
            creatorUserId = "u1", ownerUserIds = listOf("u1"),
            members = listOf(member), serverTotalCount = 11L,
            weeklyTargetCount = 115_000L
        )
        assertEquals(115_000L, group.effectiveTargetCount)
        assertEquals(11.0 / 115_000.0, group.targetProgressFraction.toDouble(), 0.000001)
        // No weekly target (old group): lifetime basis, as before.
        val legacy = group.copy(weeklyTargetCount = null)
        assertEquals(10_000_000L, legacy.effectiveTargetCount)
        assertEquals(legacy.progressFraction, legacy.targetProgressFraction, 0.000001f)
        // Custom zikr never takes the weekly basis.
        val zikr = group.copy(type = GroupType.CUSTOM_ZIKR)
        assertEquals(10_000_000L, zikr.effectiveTargetCount)
    }

    @Test
    fun shareMessage_linkFirstCodeFallback_andPastedMessageExtractsCode() {
        val group = GroupItem(
            id = "grp_link",
            name = "Sixth Year",
            inviteCode = "GV2HH8",
            type = GroupType.MAIN_DUROOD,
            creatorUserId = "creator_1",
            members = emptyList()
        )
        val message = GroupLogic.buildMergedWhatsAppInviteMessage(group)
        assertTrue(message.contains("Sixth Year"))
        assertTrue(
            message.contains(
                "Join: https://gen-lang-client-0318050933.firebaseapp.com/join/GV2HH8"
            )
        )
        assertTrue(message.contains("Invite Code: GV2HH8"))
        assertFalse(message.contains("DarkVeero"))
        // Whole pasted share message in the manual join box still works.
        assertEquals("GV2HH8", GroupLogic.extractInviteCodeInput(message))
        assertEquals(
            "GV2HH8",
            GroupLogic.extractInviteCodeInput(
                "https://gen-lang-client-0318050933.firebaseapp.com/join/GV2HH8"
            )
        )
    }

    // Owner report 22 Dec 2026: the FULL invite link
    // pasted into the "Enter invite code or paste
    // invite link" box answered "Invalid code" while
    // the bare code joined. Every realistic pasted
    // form of our own link must extract the code;
    // tails that make the value not exactly six
    // chars still reject.
    @Test
    fun pastedFullInviteLink_allRealisticFormsExtract() {
        val host = "gen-lang-client-0318050933.firebaseapp.com"
        val accepted = listOf(
            "https://$host/join/GV2HH8",
            "https://$host/join/GV2HH8/",
            "http://$host/join/GV2HH8",
            "https://gen-lang-client-0318050933.web.app/join/GV2HH8",
            "https://gen-lang-client-0318050933.web.app/join/GV2HH8/",
            "https://$host/join/GV2HH8?x=1",
            "https://$host/join/GV2HH8/?x=1",
            "https://$host/join/GV2HH8#top",
            "Join my group https://$host/join/GV2HH8 now",
            "HTTPS://GEN-LANG-CLIENT-0318050933.FIREBASEAPP.COM/join/GV2HH8",
            "HTTPS://$host/JOIN/GV2HH8",
            "https://$host/join/GV2HH8.",
            " https://$host/join/GV2HH8 \n",
            "https://$host/join/gv2hh8",
            "https://$host/join?code=GV2HH8",
            "https://gen-lang-client-0318050933.web.app/join?code=GV2HH8",
            "onecrore://join/GV2HH8/",
        )
        for (input in accepted) {
            assertEquals(input, "GV2HH8", GroupLogic.extractInviteCodeInput(input))
        }
        val rejected = listOf(
            "https://$host/join/GV2HH8/extra",
            "https://$host/join/GV2HH8-XYZ",
            "https://$host/join/GV2HH8.json",
            "https://example.com/join/GV2HH8",
            "https://gen-lang-client-0318050933.firebaseapp.com.evil.com/join/GV2HH8",
        )
        for (input in rejected) {
            assertTrue(input, GroupLogic.extractInviteCodeInput(input) != "GV2HH8")
        }
    }

    // Owner rule (16 Dec 2026): a handled invite (joined /
    // dismissed / already member) never prompts again —
    // no TTL expiry, unlike the clipboard dismissal.
    @Test
    fun handledInvite_neverExpires_andIsPerAccount() {
        val entries = setOf("GV2HH8|user_1|1000")
        assertTrue(isHandledInviteActive(entries, "GV2HH8", "user_1"))
        assertTrue(isHandledInviteActive(entries, " gv2hh8 ", "user_1"))
        // A different real account is not suppressed.
        assertFalse(isHandledInviteActive(entries, "GV2HH8", "user_2"))
        // Blank actor (auth not restored yet) still suppresses.
        assertTrue(isHandledInviteActive(entries, "GV2HH8", ""))
        // Handled signed-out suppresses after sign-in.
        assertTrue(
            isHandledInviteActive(setOf("GV2HH8||1000"), "GV2HH8", "user_1")
        )
        // Other code / corrupt entries never match.
        assertFalse(isHandledInviteActive(entries, "ABC234", "user_1"))
        assertFalse(
            isHandledInviteActive(setOf("GV2HH8|user_1|junk"), "GV2HH8", "user_1")
        )
        assertFalse(isHandledInviteActive(entries, "bad!", "user_1"))
    }

    @Test
    fun prunedHandledInviteEntries_keepsOldestHandled_dedupesAndCaps() {
        val pruned = prunedHandledInviteEntries(
            setOf(
                "gv2hh8|user_1|1000",
                "GV2HH8|user_1|2000",
                "ABC234|user_1|500",
                "junk",
                "XYZ789|bad uid|3000"
            )
        )
        assertEquals(setOf("GV2HH8|user_1|2000", "ABC234|user_1|500"), pruned)
        val many = (0 until 300).map { "A%05d|user_1|${1000 + it}".format(it) }.toSet()
        assertEquals(256, prunedHandledInviteEntries(many).size)
    }

    @Test
    fun inviteCodeForJoinedGroup_canonicalMatchOnly() {
        assertTrue(isInviteCodeForJoinedGroup("GV2HH8", listOf("ABC234", "gv2hh8")))
        assertTrue(isInviteCodeForJoinedGroup(" gv2hh8 ", listOf("GV2HH8")))
        assertFalse(isInviteCodeForJoinedGroup("GV2HH8", listOf("ABC234")))
        assertFalse(isInviteCodeForJoinedGroup("GV2HH8", emptyList()))
        assertFalse(isInviteCodeForJoinedGroup("bad!", listOf("bad!")))
    }
}
