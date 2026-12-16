package com.example

import com.example.groups.CopyInviteLinkOutcome
import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.groups.InviteLink
import com.example.groups.ShareInviteOutcome
import com.example.ui.screens.extractCopyableInviteLink
import com.example.ui.screens.inviteLinkChipLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Round 51 Area B regression tests.
 * F1) Percent-encoded dot segment between
 *     join and code survived the share-name
 *     sanitizer ("evil.com/join/%2e/FAKE12"):
 *     browsers WHATWG-normalize %2e / .%2e /
 *     %2e. / %2e%2e (any case) to the "." /
 *     ".." segments, so the tap landed on a
 *     working fake invite. The shared dot
 *     segment now takes literal or %2e dots
 *     wherever a literal dot segment rides
 *     the route, query form included; non-
 *     join URLs and three-dot segments stay.
 * F2) Urdu invite-code label survived
 *     ("کوڈ: FAKE12", "دعوت کوڈ FAKE12"):
 *     the label table was English only.
 *     Urdu labels (کوڈ, دعوت کوڈ, انوائٹ/
 *     جوائن کوڈ, دعوت کا کوڈ) and Arabic
 *     كود now take the same guard as the
 *     English bare code — punctuation
 *     delimiter / tight "=" / ہے bridge +
 *     label token, or space-only + exactly
 *     [A-Z0-9]{6}; a label with no code
 *     token and space-only lowercase stay.
 * Khas) Copy = POORA link, proven-published
 *     exact code only, chip "Invite link ·
 *     CODE", clipboard-moment recheck.
 * Written, not run (per task instruction).
 */
class GroupRound51AreaBTest {

    private fun group(name: String) = GroupItem(
        id = "grp_r51b",
        name = name,
        inviteCode = "ABC234",
        type = GroupType.MAIN_DUROOD,
        creatorUserId = "a",
        ownerUserIds = listOf("a"),
        members = emptyList(),
        serverTotalCount = 5L,
        createdAtMillis = 0L,
        updatedAtMillis = 100L,
        weeklyTargetCount = 500L
    )

    // ---- F1 percent-encoded dot segment ----

    @Test
    fun f1_shareName_percentDotSegmentStripped() {
        for (fake in listOf(
            "evil.com/join/%2e/FAKE12",
            "evil.com/join/%2E/FAKE12",
            "evil.com/join/%2e/%2e/FAKE12",
            "evil.com/join/%2e?code=FAKE12",
            "https://evil.com/join/%2e/FAKE12",
            "onecrore://join/%2e/FAKE12",
            "evil.com/%2e/join/FAKE12",
            "evil.com/%2e%2e/join/FAKE12",
            "evil.com/join/%2e%2e/FAKE12",
            "evil.com/join/.%2e/FAKE12",
            "evil.com/join/%2e./FAKE12",
            "evil.com/.%2e/join/FAKE12",
            "evil.com/%2E./join/FAKE12",
            "evil.com/join/%2e%2E?code=FAKE12",
            "evil.com/join/.%2e?code=FAKE12",
            "evil.com/join/%2e.?code=FAKE12",
            "evil.com/join/%2e/?code=FAKE12",
            "evil.com/%2e/join?code=FAKE12",
            "https://evil.com/%2e/join/%2e/FAKE12",
            "onecrore://join/%2e?code=FAKE12",
            "onecrore://join/%2e%2e/FAKE12",
            "evil.com/join/%2e/F%41KE12.json",
            "www.evil.com/join/%2e/FAKE12",
            "evil.com:8080/join/%2e/FAKE12"
        )) {
            assertEquals(
                "1 Crore Group",
                GroupLogic.sanitizeShareGroupName(fake)
            )
        }
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Halqa evil.com/join/%2e/FAKE12"
            )
        )
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "evil.com/join/%2e/FAKE12 Halqa"
            )
        )
    }

    @Test
    fun f1_shareName_legitPreserved() {
        for (name in listOf(
            "example.com/./about",
            "example.com/%2e/about",
            "example.com/%2e%2e/about",
            "example.com/about?code=FAKE12",
            "evil.com/join/well-known",
            "evil.com/join/%2e/well-known",
            "evil.com/join/%2e/FAKE12.34",
            "evil.com/join/%2e%2e%2e/FAKE12",
            "evil.com/join/%2e%2e%2e?code=FAKE12",
            "evil.com/join/FAKE123",
            // Round 57 Area B: join-us is a
            // route segment now and strips
            // (GroupRound57AreaBTest).
            "example.com/about-us?code=FAKE-12",
            "Durood Code Circle",
            "Join Durood Group"
        )) {
            assertEquals(
                name,
                GroupLogic.sanitizeShareGroupName(name)
            )
        }
    }

    // ---- F2 Urdu / Arabic invite-code label ----

    @Test
    fun f2_shareName_urduLabelStripped() {
        for (fake in listOf(
            "کوڈ: FAKE12",
            "دعوت کوڈ FAKE12",
            "کوڈ FAKE12",
            "دعوت کوڈ: FAKE12",
            "کوڈ:FAKE12",
            "کوڈ=FAKE12",
            "کوڈ = FAKE12",
            "کوڈ|FAKE12",
            "کوڈ-FAKE12",
            "کوڈ، FAKE12",
            "کوڈ:: FAKE12",
            "کوڈ/FAKE12",
            "کوڈ_FAKE12",
            "کوڈ؟ FAKE12",
            "دعوتِ کوڈ FAKE12",
            "دعوت‌کوڈ FAKE12",
            "دعوتکوڈ FAKE12",
            "انوائٹ کوڈ FAKE12",
            "جوائن کوڈ: FAKE12",
            "دعوت کا کوڈ FAKE12",
            "کوڈ ہے FAKE12",
            "کوڈ یہ ہے FAKE12",
            "دعوت کوڈ ہے FAKE12",
            "کوڈ نمبر FAKE12",
            "کوڈ نمبر: FAKE12",
            "کوڈ is FAKE12",
            "کوڈ: fake12",
            "کوڈ: FAKE_12",
            "کوڈ FAKE-12",
            "كود: FAKE12",
            "كود FAKE12",
            "دعوة كود FAKE12",
            "كود الدعوة FAKE12",
            "کود: FAKE12"
        )) {
            assertEquals(
                "1 Crore Group",
                GroupLogic.sanitizeShareGroupName(fake)
            )
        }
        assertEquals(
            "حلقه",
            GroupLogic.sanitizeShareGroupName(
                "حلقه کوڈ: FAKE12"
            )
        )
        assertEquals(
            "حلقه",
            GroupLogic.sanitizeShareGroupName(
                "کوڈ: FAKE12 حلقه"
            )
        )
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Halqa دعوت کوڈ FAKE12"
            )
        )
    }

    @Test
    fun f2_shareName_legitPreserved() {
        for (name in listOf(
            "کوڈ سرکل",
            "دعوت کوڈ سرکل",
            "کوڈ fake12",
            "دعوت کوڈ fake12",
            "کوڈنگ سرکل",
            "کوڈنگ: FAKE12",
            "بارکوڈ سرکل",
            "کوڈ: well-known",
            "کوڈ FAKE12-34",
            "کوڈ: FAKE12-34",
            "?کوڈ=FAKE12",
            "example.com/about?کوڈ=FAKE12",
            "کوڈ ہے سرکل",
            "کوڈ نمبر سرکل",
            "دعوت سرکل",
            "كود سرکل",
            "حلقه درود",
            "کوڈ123456"
        )) {
            assertEquals(
                name,
                GroupLogic.sanitizeShareGroupName(name)
            )
        }
    }

    @Test
    fun f1f2_shareMessage_onlyRealInviteLines() {
        val message =
            GroupLogic.buildMergedWhatsAppInviteMessage(
                group(
                    name = "کوڈ: FAKE12 " +
                        "evil.com/join/%2e/FAKE12"
                )
            )
        val lines = message.lines()
        assertEquals(3, lines.size)
        assertEquals("1 Crore Group", lines[0])
        assertEquals(
            "Join: https://gen-lang-client-0318050933" +
                ".firebaseapp.com/join/ABC234",
            lines[1]
        )
        assertEquals("Invite Code: ABC234", lines[2])
        assertFalse(message.contains("FAKE"))
    }

    // ---- Khas full-link copy ----

    @Test
    fun khas_copyIsFullLinkProvenPublishedExactOnly() {
        assertEquals(
            "Invite link · ABC234",
            inviteLinkChipLabel("ABC234")
        )
        assertEquals(
            "https://gen-lang-client-0318050933" +
                ".firebaseapp.com/join/ABC234",
            extractCopyableInviteLink("ABC234")
        )
        assertEquals(
            "https://gen-lang-client-0318050933" +
                ".firebaseapp.com/join/ABC234",
            InviteLink.buildInviteLink("ABC234")
        )
        assertNull(extractCopyableInviteLink("abc234"))
        assertNull(extractCopyableInviteLink(" ABC234 "))
        assertNull(extractCopyableInviteLink("ABC-234"))
        assertNull(extractCopyableInviteLink(""))
        assertEquals(
            CopyInviteLinkOutcome.Ready,
            GroupRepository.copyInviteLinkDecision(
                exactCode = true,
                publishOwed = false,
                publishOutcome = ShareInviteOutcome.Published
            )
        )
        assertEquals(
            CopyInviteLinkOutcome.NotReady,
            GroupRepository.copyInviteLinkDecision(
                exactCode = true,
                publishOwed = true,
                publishOutcome = ShareInviteOutcome.Unpublished
            )
        )
        // Clipboard-moment membership/code recheck.
        assertEquals(
            CopyInviteLinkOutcome.Ready,
            GroupRepository.copyClipboardRecheckDecision(
                membershipValid = true,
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
            CopyInviteLinkOutcome.BlockedNotMember,
            GroupRepository.copyClipboardRecheckDecision(
                membershipValid = false,
                currentCode = "ABC234",
                preparedCode = "ABC234"
            )
        )
    }
}
