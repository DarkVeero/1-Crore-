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
 * Round 63 Area B regression tests.
 * F1) Plurals Commanders / Wardens
 *     / Officers / Marshals /
 *     Lieutenants / Colonels /
 *     Majors / Sergeants /
 *     Inspectors / Constables /
 *     Elders / Guardians /
 *     Custodians / Trustees /
 *     Keepers / Holders / Bearers /
 *     Proprietors / Landlords /
 *     Headmen / Conveners / Judges
 *     / Justices / Queens /
 *     Princesses / Emperors /
 *     Sultans / Nawabs / Rajas /
 *     Ranis / Licenses / Licences /
 *     Certificates / Diplomas /
 *     Degrees / Visas / Passports /
 *     Identities / Permits on all
 *     surfaces (bare strip+extract,
 *     route, param, subdomain, link
 *     matrix), with guards.
 * F2) Plurals Heads / Mods / Crews
 *     / Helpers / Subscribers /
 *     Viewers / Audiences /
 *     Participants / Attendees /
 *     Players / Users / Customers /
 *     Clients / Partners / Sponsors
 *     / Donors / Patrons /
 *     Benefactors / Contributors /
 *     Organizers / Coordinators /
 *     Managers / Supervisors /
 *     Directors / Presidents /
 *     Chairmen / Secretaries /
 *     Treasurers / Founders /
 *     Creators / Authors / Editors
 *     / Publishers / Hosts /
 *     Speakers / Newcomers /
 *     Beginners / Starters /
 *     Regulars / Kings / Princes /
 *     Heroes / Legends / Champions
 *     / Winners / Usernames /
 *     Badges / Cards / Keycards /
 *     Stamps / Seals / Signatures /
 *     Permissions / Grants /
 *     Approvals / Verifications /
 *     Confirmations / Enrollments /
 *     Subscriptions / Passcodes /
 *     Passwords / Passphrases as
 *     route / param / subdomain,
 *     host+bare; about / home
 *     guards stay.
 * F3) Admiral / Corporal /
 *     Governor / Mayor / Senator /
 *     Minister / Ambassador /
 *     Chancellor / Principal / Dean
 *     / Professor / Doctor /
 *     Teacher / Student / Scholar
 *     on all surfaces, with guards.
 *     Community / religious words
 *     stay owner-decision separate.
 * F4) Bridges hamare group mein /
 *     me aao, hamare saath aao,
 *     invite qabool karo, link /
 *     button par click karo, group
 *     ke member ban jao, group
 *     mein / me shamil jao /
 *     shamil ho jao / aa jao;
 *     heads Code / Kod / Link /
 *     Invite / Join / Group; a
 *     bridge (or partial bridge)
 *     with no code token after it
 *     stays legit.
 * F5) Separators U+2236 U+205A
 *     U+02D0 U+A4FD U+FF1A extract;
 *     boundary: trailing alone
 *     (label and link) extracts,
 *     mark+extra rejects.
 * Khas) Copy = POORA link, proven-
 *     published exact code only, chip
 *     "Invite link · CODE", clipboard-
 *     moment recheck, zero code-only.
 * Written, not run (per task
 * instruction; Gradle blocked).
 */
class GroupRound63AreaBTest {

    private fun group(name: String) = GroupItem(
        id = "grp_r63b",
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

    private fun assertStrips(label: String) {
        for (fake in listOf(
            "$label: FAKE12",
            "$label FAKE12",
            "$label: fake12"
        )) {
            assertEquals(
                "1 Crore Group",
                GroupLogic.sanitizeShareGroupName(fake)
            )
        }
        for (name in listOf(
            "$label Circle",
            "$label fake12"
        )) {
            assertEquals(
                name,
                GroupLogic.sanitizeShareGroupName(name)
            )
        }
    }

    private fun assertExtracts(label: String) {
        for (input in listOf(
            "$label: ABC234",
            "$label ABC234",
            "${label.lowercase()}: abc234"
        )) {
            assertEquals(
                "ABC234",
                GroupLogic
                    .extractInviteCodeInput(input)
            )
        }
        for (input in listOf(
            "$label abc234",
            "$label: ABC-234",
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
            "https://$w.evil.com/FAKE12"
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

    private val pluralsF1 = listOf(
        "Commanders", "Wardens", "Officers",
        "Marshals", "Lieutenants", "Colonels",
        "Majors", "Sergeants", "Inspectors",
        "Constables", "Elders", "Guardians",
        "Custodians", "Trustees", "Keepers",
        "Holders", "Bearers", "Proprietors",
        "Landlords", "Headmen", "Conveners",
        "Judges", "Justices", "Queens",
        "Princesses", "Emperors", "Sultans",
        "Nawabs", "Rajas", "Ranis",
        "Licenses", "Licences", "Certificates",
        "Diplomas", "Degrees", "Visas",
        "Passports", "Identities", "Permits"
    )

    private val pluralsF2 = listOf(
        "Heads", "Mods", "Crews", "Helpers",
        "Subscribers", "Viewers", "Audiences",
        "Participants", "Attendees", "Players",
        "Users", "Customers", "Clients",
        "Partners", "Sponsors", "Donors",
        "Patrons", "Benefactors",
        "Contributors", "Organizers",
        "Coordinators", "Managers",
        "Supervisors", "Directors",
        "Presidents", "Chairmen",
        "Secretaries", "Treasurers",
        "Founders", "Creators", "Authors",
        "Editors", "Publishers", "Hosts",
        "Speakers", "Newcomers", "Beginners",
        "Starters", "Regulars", "Kings",
        "Princes", "Heroes", "Legends",
        "Champions", "Winners", "Usernames",
        "Badges", "Cards", "Keycards",
        "Stamps", "Seals", "Signatures",
        "Permissions", "Grants", "Approvals",
        "Verifications", "Confirmations",
        "Enrollments", "Subscriptions",
        "Passcodes", "Passwords",
        "Passphrases"
    )

    private val titlesF3 = listOf(
        "Admiral", "Corporal", "Governor",
        "Mayor", "Senator", "Minister",
        "Ambassador", "Chancellor",
        "Principal", "Dean", "Professor",
        "Doctor", "Teacher", "Student",
        "Scholar"
    )

    // ---- F1/F3 all surfaces ----

    @Test
    fun f1f3_shareName_allSurfaces() {
        for (label in pluralsF1 + titlesF3) {
            assertStrips(label)
            assertExtracts(label)
            assertRouteParamSubdomain(label)
            // Link matrix prefix too.
            assertStrips("$label link")
            assertEquals(
                "ABC234",
                GroupLogic.extractInviteCodeInput(
                    "$label link: ABC234"
                )
            )
        }
        // Community / religious words stay
        // owner-decision separate.
        for (label in listOf(
            "Society", "Imam", "Halqa",
            "Team", "Majlis", "Jamaat",
            "Tester"
        )) {
            for (name in listOf(
                "$label: FAKE12",
                "$label FAKE12"
            )) {
                assertEquals(
                    name,
                    GroupLogic
                        .sanitizeShareGroupName(name)
                )
            }
            assertTrue(
                label,
                GroupLogic.extractInviteCodeInput(
                    "$label: ABC234"
                ) != "ABC234"
            )
        }
    }

    // ---- F2 route / param / subdomain ----

    @Test
    fun f2_shareName_routesParamsSubdomains() {
        for (word in pluralsF2) {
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

    // ---- F4 bridges ----

    @Test
    fun f4_shareName_bridgesStripped() {
        val bridges = listOf(
            "hamare group mein aao",
            "hamare group me aao",
            "hamare saath aao",
            "invite qabool karo",
            "link par click karo",
            "button par click karo",
            "group ke member ban jao",
            "group mein shamil jao",
            "group mein shamil ho jao",
            "group mein aa jao",
            "group me shamil jao",
            "group me aa jao"
        )
        val partials = listOf(
            "hamare group", "hamare saath",
            "invite qabool", "link par",
            "button par click",
            "group ke member",
            "group mein shamil",
            "group mein aa", "hamare",
            "qabool karo"
        )
        for (head in listOf(
            "Code", "Kod", "Link", "Invite",
            "Join", "Group"
        )) {
            for (bridge in bridges) {
                for (fake in listOf(
                    "$head $bridge: FAKE12",
                    "$head $bridge FAKE12",
                    "$head $bridge: fake12"
                )) {
                    assertEquals(
                        "1 Crore Group",
                        GroupLogic
                            .sanitizeShareGroupName(
                                fake
                            )
                    )
                }
                // Legit: no code token after
                // the bridge stays whole.
                assertEquals(
                    "$head $bridge Halqa",
                    GroupLogic
                        .sanitizeShareGroupName(
                            "$head $bridge Halqa"
                        )
                )
            }
            // Partial bridges with no code
            // token stay whole too.
            for (partial in partials) {
                assertEquals(
                    "$head $partial Halqa",
                    GroupLogic
                        .sanitizeShareGroupName(
                            "$head $partial Halqa"
                        )
                )
            }
        }
        // The -e- qualifier judges the new
        // bridge heads whole too.
        assertEquals(
            "1 Crore Group",
            GroupLogic.sanitizeShareGroupName(
                "Kod-e-dawat hamare group " +
                    "mein aao FAKE12"
            )
        )
        assertEquals(
            "Kod-e-dawat hamare group " +
                "mein aao Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Kod-e-dawat hamare group " +
                    "mein aao Halqa"
            )
        )
        assertEquals(
            "1 Crore Group",
            GroupLogic.sanitizeShareGroupName(
                "Kod-e-dawat invite qabool " +
                    "karo FAKE12"
            )
        )
        assertEquals(
            "1 Crore Group",
            GroupLogic.sanitizeShareGroupName(
                "Kod-e-dawat link par click " +
                    "karo FAKE12"
            )
        )
        assertEquals(
            "1 Crore Group",
            GroupLogic.sanitizeShareGroupName(
                "Kod-e-dawat group ke member " +
                    "ban jao FAKE12"
            )
        )
    }

    @Test
    fun f1f4_shareMessage_onlyRealInviteLines() {
        val message =
            GroupLogic.buildMergedWhatsAppInviteMessage(
                group(
                    name = "Commanders: FAKE12 " +
                        "evil.com/admiral/FAKE12"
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

    // ---- F5 join-box separator + boundary ----

    @Test
    fun f5_joinBox_separatorExtracts() {
        val marks = listOf(
            "\u2236", "\u205A", "\u02D0",
            "\uA4FD", "\uFF1A"
        )
        for (mark in marks) {
            assertEquals(
                "ABC234",
                GroupLogic.extractInviteCodeInput(
                    "Code $mark ABC234"
                )
            )
            assertEquals(
                "ABC234",
                GroupLogic.extractInviteCodeInput(
                    "Code${mark}ABC234"
                )
            )
            assertEquals(
                "ABC234",
                GroupLogic.extractInviteCodeInput(
                    "Code${mark}abc234"
                )
            )
            assertEquals(
                "1 Crore Group",
                GroupLogic.sanitizeShareGroupName(
                    "Code $mark FAKE12"
                )
            )
        }
    }

    @Test
    fun f5_joinBox_boundaryTrailingLink() {
        val marks = listOf(
            "\u2236", "\u205A", "\u02D0",
            "\uA4FD", "\uFF1A"
        )
        val link = "https://gen-lang-client-" +
            "0318050933.firebaseapp" +
            ".com/join/ABC234"
        val query = "https://gen-lang-client-" +
            "0318050933.firebaseapp" +
            ".com/join?code=ABC234"
        for (mark in marks) {
            // Trailing alone extracts:
            // label, path link, query link.
            assertEquals(
                "ABC234",
                GroupLogic.extractInviteCodeInput(
                    "Code: ABC234$mark"
                )
            )
            assertEquals(
                "ABC234",
                GroupLogic.extractInviteCodeInput(
                    "Code: ABC234$mark extra"
                )
            )
            assertEquals(
                "ABC234",
                GroupLogic.extractInviteCodeInput(
                    link + mark
                )
            )
            assertEquals(
                "ABC234",
                GroupLogic.extractInviteCodeInput(
                    link + mark + " extra"
                )
            )
            assertEquals(
                "ABC234",
                GroupLogic.extractInviteCodeInput(
                    query + mark
                )
            )
            assertEquals(
                "ABC234",
                GroupLogic.extractInviteCodeInput(
                    "onecrore://join/ABC234$mark"
                )
            )
            // Mark + extra segment rejects.
            assertTrue(
                mark,
                GroupLogic.extractInviteCodeInput(
                    "Code: ABC234${mark}extra"
                ) != "ABC234"
            )
            assertTrue(
                mark,
                GroupLogic.extractInviteCodeInput(
                    link + mark + "extra"
                ) != "ABC234"
            )
            assertTrue(
                mark,
                GroupLogic.extractInviteCodeInput(
                    query + mark + "extra"
                ) != "ABC234"
            )
            assertTrue(
                mark,
                GroupLogic.extractInviteCodeInput(
                    "onecrore://join/ABC234" +
                        "${mark}extra"
                ) != "ABC234"
            )
        }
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
