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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Round 64 Area B regression tests.
 * F1) Singular community /
 *     religious Society / Imam /
 *     Masjid / Mosque / Madrasa /
 *     Madrasah / Jamia / Anjuman /
 *     Committee / Council /
 *     Association / Foundation /
 *     Union / Club / Forum /
 *     Network / Mission / Movement
 *     / Khanqah / Dargah / Mazar /
 *     Darbar / Astana / Mufti /
 *     Maulana / Molana / Allama /
 *     Hafiz / Qari / Sheikh /
 *     Shaykh / Pir / Murshid /
 *     Ustad / Khatib / Muazzin /
 *     Muezzin / Khadim / Nazim /
 *     Ameer / Amir / Haji / Syed /
 *     Baba / Khwaja / Buzurg /
 *     Wali / Trust / Tester as
 *     route / param / subdomain
 *     only (INVITE_ROUTE_BASE,
 *     INVITE_CODE_PARAM and the
 *     subdomain alternation), host
 *     and bare route. Guards:
 *     about value / tail, FAKE123
 *     tail, bare lowercase route
 *     token and a paramx= name all
 *     stay; a legit "<word> Circle"
 *     name stays whole.
 *     Bare label strip / extract
 *     stays owner-decision
 *     separate: "<word>: FAKE12"
 *     and "<word> FAKE12" are not
 *     stripped and do not extract.
 *     Plurals are out of scope:
 *     the plural route / param /
 *     subdomain forms stay whole.
 * Khas) Copy = POORA link, proven-
 *     published exact code only, chip
 *     "Invite link · CODE", clipboard-
 *     moment recheck, zero code-only.
 * Written, not run (per task
 * instruction; Gradle blocked).
 */
class GroupRound64AreaBTest {

    private fun group(name: String) = GroupItem(
        id = "grp_r64b",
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

    private val words = listOf(
        "Society", "Imam", "Masjid",
        "Mosque", "Madrasa", "Madrasah",
        "Jamia", "Anjuman", "Committee",
        "Council", "Association",
        "Foundation", "Union", "Club",
        "Forum", "Network", "Mission",
        "Movement", "Khanqah", "Dargah",
        "Mazar", "Darbar", "Astana",
        "Mufti", "Maulana", "Molana",
        "Allama", "Hafiz", "Qari",
        "Sheikh", "Shaykh", "Pir",
        "Murshid", "Ustad", "Khatib",
        "Muazzin", "Muezzin", "Khadim",
        "Nazim", "Ameer", "Amir",
        "Haji", "Syed", "Baba",
        "Khwaja", "Buzurg", "Wali",
        "Trust", "Tester"
    )

    private fun assertRouteParamSubdomain(
        word: String
    ) {
        val w = word.lowercase()
        for (fake in listOf(
            "evil.com/$w/FAKE12",
            "evil.com/$w/fake12",
            "$w/FAKE12",
            "evil.com/join?$w=FAKE12",
            "join?$w=fake12",
            "$w.evil.com/FAKE12",
            "$w.evil.com/fake12",
            "https://$w.evil.com/FAKE12",
            "evil.com/$w;$w=FAKE12",
            "$w;$w=FAKE12"
        )) {
            assertEquals(
                "1 Crore Group",
                GroupLogic
                    .sanitizeShareGroupName(fake)
            )
        }
        for (name in listOf(
            "evil.com/$w/about",
            "evil.com/$w/FAKE123",
            "$w/FAKE123",
            "$w/fake12",
            "join?$w=about",
            "join?$w=FAKE123",
            "join?${w}x=FAKE12",
            "$w.evil.com/about",
            "$w.evil.com/FAKE123"
        )) {
            assertEquals(
                name,
                GroupLogic
                    .sanitizeShareGroupName(name)
            )
        }
    }

    // ---- F1 route / param / subdomain ----

    @Test
    fun f1_shareName_routesParamsSubdomains() {
        for (word in words) {
            assertRouteParamSubdomain(word)
        }
        for (guard in listOf(
            "about", "home", "page", "site",
            "help", "info"
        )) {
            for (name in listOf(
                "evil.com/$guard/FAKE12",
                "$guard/FAKE12",
                "$guard.evil.com/FAKE12",
                "join?$guard=FAKE12"
            )) {
                assertEquals(
                    name,
                    GroupLogic
                        .sanitizeShareGroupName(name)
                )
            }
        }
    }

    // ---- F1 bare strip / extract left alone ----

    @Test
    fun f1_bareLabel_staysOwnerDecision() {
        for (label in words) {
            for (name in listOf(
                "$label: FAKE12",
                "$label FAKE12",
                "$label Circle",
                "$label fake12"
            )) {
                assertEquals(
                    name,
                    GroupLogic
                        .sanitizeShareGroupName(name)
                )
            }
            for (input in listOf(
                "$label: ABC234",
                "$label ABC234",
                "?${label.lowercase()}=ABC234"
            )) {
                assertTrue(
                    input,
                    GroupLogic
                        .extractInviteCodeInput(
                            input
                        ) != "ABC234"
                )
            }
        }
    }

    // ---- F1 plurals out of scope ----

    @Test
    fun f1_plurals_outOfScopeStay() {
        for (word in words) {
            val w = word.lowercase()
            val plural = if (w == "society") {
                "societies"
            } else {
                w + "s"
            }
            for (name in listOf(
                "evil.com/$plural/FAKE12",
                "$plural/FAKE12",
                "join?$plural=FAKE12",
                "$plural.evil.com/FAKE12"
            )) {
                assertEquals(
                    name,
                    GroupLogic
                        .sanitizeShareGroupName(name)
                )
            }
        }
    }

    @Test
    fun f1_shareMessage_onlyRealInviteLines() {
        val message =
            GroupLogic.buildMergedWhatsAppInviteMessage(
                group(
                    name = "evil.com/society/FAKE12 " +
                        "imam.evil.com/FAKE12"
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
