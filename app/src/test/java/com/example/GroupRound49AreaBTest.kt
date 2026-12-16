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
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Round 49 Area B regression tests.
 * F1) Share separator incomplete: the URL
 *     token knew only the hyphen and the label
 *     token only - _ . / – — −, yet
 *     normalizeInviteCode strips EVERY
 *     non-alphanumeric — so a URL code split
 *     as FAKE_12 / FAKE.12 / FAKE/12 / FAKE–12
 *     / FAKE--12 / FAKE-1-2 (path, ?code=,
 *     https, onecrore) and a label code split
 *     as FAKE:12 / FAKE,12 / FAKE|12 / FAKE\12
 *     / FAKE+12 / FAKE=12 / FAKE~12 / FAKE·12
 *     / FAKE•12 / FAKE：12 / FAKE 12 /
 *     FAKE--12 / FAKE-1-2 survived in the
 *     share name and normalize back to FAKE12.
 *     One shared token now: exactly six ASCII
 *     alphanumerics with any single/repeated
 *     non-alphanumeric run between any of
 *     them, URL and label alike; longer words
 *     (well-known, well.known, my_group)
 *     stay byte-identical.
 * Khas) Copy = POORA link, proven-published
 *     exact code only, chip "Invite link · CODE".
 * Written, not run (per task instruction).
 */
@RunWith(RobolectricTestRunner::class)
class GroupRound49AreaBTest {

    private fun group(
        id: String = "grp_r49b",
        name: String = "Halqa",
        inviteCode: String = "ABC234"
    ) = GroupItem(
        id = id,
        name = name,
        inviteCode = inviteCode,
        type = GroupType.MAIN_DUROOD,
        creatorUserId = "a",
        ownerUserIds = listOf("a"),
        members = emptyList(),
        serverTotalCount = 5L,
        createdAtMillis = 0L,
        updatedAtMillis = 100L,
        weeklyTargetCount = 500L
    )

    // ---- F1 share separator: URL forms ----

    @Test
    fun f1_shareName_urlAnySeparatorStripped() {
        for (fake in listOf(
            "evil.com/join/FAKE_12",
            "evil.com/join/FAKE.12",
            "evil.com/join/FAKE/12",
            "evil.com/join/FAKE–12",
            "evil.com/join/FAKE|12",
            "evil.com/join/FAKE+12",
            "evil.com/join/FAKE--12",
            "evil.com/join/FAKE-1-2",
            "evil.com/join/FAKE 12",
            "evil.com/join/FAKE%5F12",
            "evil.com/join?code=FAKE_12",
            "evil.com/join?code=FAKE--12",
            "www.evil.com/join/FAKE.12",
            "www.evil.com/join/?code=FAKE-1-2",
            "https://evil.com/join/FAKE_12",
            "https://evil.com/join/FAKE/12",
            "https://evil.com/join?code=FAKE.12",
            "onecrore://join/FAKE_12",
            "onecrore://join/FAKE--12",
            "onecrore://join?code=FAKE/12",
            "evil.com/join#code=FAKE_12",
            "evil.com//join/FAKE_12",
            "evil.com/join//FAKE_12",
            "evil.com:8080/join/FAKE_12"
        )) {
            assertEquals(
                "1 Crore Group",
                GroupLogic.sanitizeShareGroupName(fake)
            )
        }
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Halqa evil.com/join/FAKE_12"
            )
        )
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Halqa evil.com/join/FAKE 12"
            )
        )
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "evil.com/join/FAKE/12 Halqa"
            )
        )
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Join: evil.com/join?x=1&code=FAKE_12 Halqa"
            )
        )
        // Structural suffixes still swallow whole.
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "evil.com/join/FAKE12.html Halqa"
            )
        )
        assertEquals(
            "1 Crore Group",
            GroupLogic.sanitizeShareGroupName(
                "evil.com/join/FAKE-12/extra"
            )
        )
        assertEquals(
            "1 Crore Group",
            GroupLogic.sanitizeShareGroupName(
                "evil.com/join?code=FAKE_12&ref=x"
            )
        )
    }

    // ---- F1 share separator: label forms ----

    @Test
    fun f1_shareName_labelAnySeparatorStripped() {
        for (fake in listOf(
            "Invite Code: FAKE:12",
            "Invite Code: FAKE,12",
            "Invite Code: FAKE|12",
            "Invite Code: FAKE\\12",
            "Invite Code: FAKE+12",
            "Invite Code: FAKE=12",
            "Invite Code: FAKE~12",
            "Invite Code: FAKE·12",
            "Invite Code: FAKE•12",
            "Invite Code: FAKE：12",
            "Invite Code: FAKE 12",
            "Invite Code: FAKE--12",
            "Invite Code: FAKE-1-2",
            "Invite Code: F A K E 1 2",
            "Invite Code: FAKE - 12",
            "Invite Code: FAKE_-12",
            "Invite Code: FAKE::12",
            "Code: FAKE:12",
            "Code: FAKE 12",
            "Code: FAKE--12",
            "Code: FAKE•12",
            "Code: FAKE：12",
            "Code: 123456",
            "Join Code: FAKE|12",
            // Label delimiters: any run around
            // invite/join + code(s), spaced
            // punctuation for a bare code.
            "Invite Code - FAKE12",
            "Invite Code = FAKE_12",
            "Invite.Code: FAKE12",
            "Invite.Code = FAKE12",
            "Invite codes: FAKE12",
            "invite_code: FAKE|12",
            "Code = FAKE12",
            "Code - FAKE_12",
            "Codes: FAKE12",
            "#code: FAKE|12"
        )) {
            assertEquals(
                "1 Crore Group",
                GroupLogic.sanitizeShareGroupName(fake)
            )
        }
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Halqa Invite Code: FAKE 12"
            )
        )
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Invite Code: FAKE:12 Halqa"
            )
        )
        assertEquals(
            "Halqa Durood",
            GroupLogic.sanitizeShareGroupName(
                "Halqa Code: FAKE|12 Durood"
            )
        )
        assertEquals(
            "Durood",
            GroupLogic.sanitizeShareGroupName(
                "Code: ABC 234 Durood"
            )
        )
        // A space after the sixth alphanumeric
        // is a word boundary, and a trailing
        // sentence mark leaves no edge junk.
        assertEquals(
            "Durood",
            GroupLogic.sanitizeShareGroupName(
                "Invite Code: FAKE12 Durood"
            )
        )
        assertEquals(
            "Durood",
            GroupLogic.sanitizeShareGroupName(
                "Invite Code: FAKE12. Durood"
            )
        )
        assertEquals(
            "1 Crore Group",
            GroupLogic.sanitizeShareGroupName(
                "Invite Code: FAKE12!"
            )
        )
    }

    // ---- F1 legit names preserved ----

    @Test
    fun f1_shareName_legitPreserved() {
        for (name in listOf(
            "Halqa",
            "Invite Code Study Circle",
            "Invite Code: well-known",
            "Invite Code: well.known",
            "Invite Code: my_group",
            "Invite Code: check-in",
            "Invite Code: FAKE-123",
            "Invite Code: FAKE.12.34",
            "Invite Code: FAKE-12-34",
            "Invite Code: FAKE 123",
            "Invite Code: Halqa Durood",
            "Join Durood Group",
            "Durood Code Circle",
            "decode: FAKE12",
            "evil.com/join/well-known",
            "evil.com/join/well.known",
            "evil.com/join/my_group",
            "evil.com/join?code=well-known",
            "evil.com/join/FAKE-123",
            "evil.com/join/FAKE-12-34",
            "evil.com/join/FAKE123",
            "example.com/about?code=FAKE-12",
            "example.com/about#code=FAKE12",
            // Round 57 Area B: join-us is a
            // route segment now and strips
            // (GroupRound57AreaBTest).
            "example.com/about-us?code=FAKE-12",
            "Join https://example.com/about",
            "Halqa:",
            "حلقہ درود",
            "Invite Code: حلقہ",
            "🔥 Halqa 🔥"
        )) {
            assertEquals(
                name,
                GroupLogic.sanitizeShareGroupName(name)
            )
        }
        // Urdu remainder survives a strip.
        assertEquals(
            "حلقہ درود",
            GroupLogic.sanitizeShareGroupName(
                "حلقہ درود Invite Code: FAKE 12"
            )
        )
    }

    @Test
    fun f1_shareMessage_onlyRealInviteLines() {
        val message =
            GroupLogic.buildMergedWhatsAppInviteMessage(
                group(
                    name = "evil.com/join/FAKE_12 " +
                        "Invite Code: FAKE:12"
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
        assertEquals(
            CopyInviteLinkOutcome.NotReady,
            GroupRepository.copyInviteLinkDecision(
                exactCode = true,
                publishOwed = true,
                publishOutcome = null
            )
        )
    }
}
