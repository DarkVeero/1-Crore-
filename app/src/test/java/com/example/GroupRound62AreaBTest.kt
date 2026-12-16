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
 * Round 62 Area B regression tests.
 * F1) Plurals Chiefs / Bosses /
 *     Heads / Captains / Moderators
 *     / Mods / Crews / Helpers /
 *     Volunteers / Subscribers /
 *     Followers / Viewers /
 *     Audiences / Participants /
 *     Attendees / Players / Users /
 *     Customers / Clients / Partners
 *     / Sponsors / Donors / Patrons
 *     / Benefactors / Contributors /
 *     Organizers / Coordinators /
 *     Managers / Supervisors /
 *     Directors / Presidents /
 *     Chairmen / Secretaries /
 *     Treasurers / Founders /
 *     Creators / Authors / Editors /
 *     Publishers / Hosts / Speakers
 *     / Newcomers / Beginners /
 *     Starters / Regulars / Kings /
 *     Princes / Heroes / Legends /
 *     Champions / Winners /
 *     Usernames / Badges / Cards /
 *     Keycards / Stamps / Seals /
 *     Signatures / Permissions /
 *     Grants / Approvals /
 *     Verifications / Confirmations
 *     / Enrollments / Subscriptions
 *     / Passcodes / Passwords /
 *     Passphrases share-strip and
 *     join-box extract, with guards.
 * F2) Titles Commander / Warden /
 *     Officer / Marshal / Lieutenant
 *     / Colonel / Major / Sergeant /
 *     Inspector / Constable / Elder
 *     / Guardian / Custodian /
 *     Trustee / Keeper / Holder /
 *     Bearer / Proprietor / Landlord
 *     / Headman / Convener / Judge /
 *     Justice / Queen / Princess /
 *     Emperor / Sultan / Nawab /
 *     Raja / Rani share-strip and
 *     extract, with guards. Society /
 *     Imam and kin community /
 *     religious words stay
 *     owner-decision separate.
 * F3) Routes / params / subdomains
 *     for the F2 titles plus leaders
 *     / chiefs / bosses / captains /
 *     moderators / volunteers /
 *     followers / owners / admins,
 *     host+bare; about / home guards
 *     stay.
 * F4) Bare Exclusive / Personal /
 *     Unique / Special / New /
 *     Fresh / Latest / Updated /
 *     Changed / License / Licence /
 *     Certificate / Diploma /
 *     Degree / Visa / Passport /
 *     Identity on all surfaces
 *     (bare strip+extract, route,
 *     param, subdomain, link matrix);
 *     Permit bare / param /
 *     subdomain / extract (route
 *     already rode it).
 * F5) Bridges group mein / me aao /
 *     shamil ho, hamare saath shamil
 *     ho, saath shamil ho, shamil
 *     ho, join ho, group ke member
 *     bano, aao / chalo group mein,
 *     group mein chalo, invite
 *     accept karo, link / button
 *     dabao; heads Code / Kod /
 *     Link / Invite / Join / Group;
 *     a bridge with no code token
 *     after it stays legit.
 * F6) Multilingual Liên kết nhóm,
 *     समूह आमंत्रण, দল লিঙ্ক, and
 *     confirm رابط المجموعة, Код
 *     группы (titlecase fold twin
 *     Koд), Ссылка группы, Grup
 *     bağlantısı, دعوت کوڈ, رمز
 *     الدعوة, رمز المجموعة, Mã mời.
 * F7) Join-box separators ﹕ ։ ፥ ⸮
 *     ‽ ⁈ ⁇ ⁉ ‼ ⸘ ꞉ ˸ ⠒ ︓ ﹔ extract;
 *     boundary ‽ ⸘ ꞉ ˸ ⠒ ︓ ։ ፥:
 *     trailing alone extracts,
 *     mark+extra rejects.
 * Khas) Copy = POORA link, proven-
 *     published exact code only, chip
 *     "Invite link · CODE", clipboard-
 *     moment recheck, zero code-only.
 * Written, not run (per task
 * instruction; Gradle blocked).
 */
class GroupRound62AreaBTest {

    private fun group(name: String) = GroupItem(
        id = "grp_r62b",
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

    private val plurals = listOf(
        "Chiefs", "Bosses", "Heads",
        "Captains", "Moderators", "Mods",
        "Crews", "Helpers", "Volunteers",
        "Subscribers", "Followers",
        "Viewers", "Audiences",
        "Participants", "Attendees",
        "Players", "Users", "Customers",
        "Clients", "Partners", "Sponsors",
        "Donors", "Patrons", "Benefactors",
        "Contributors", "Organizers",
        "Coordinators", "Managers",
        "Supervisors", "Directors",
        "Presidents", "Chairmen",
        "Secretaries", "Treasurers",
        "Founders", "Creators", "Authors",
        "Editors", "Publishers", "Hosts",
        "Speakers", "Newcomers",
        "Beginners", "Starters",
        "Regulars", "Kings", "Princes",
        "Heroes", "Legends", "Champions",
        "Winners", "Usernames", "Badges",
        "Cards", "Keycards", "Stamps",
        "Seals", "Signatures",
        "Permissions", "Grants",
        "Approvals", "Verifications",
        "Confirmations", "Enrollments",
        "Subscriptions", "Passcodes",
        "Passwords", "Passphrases"
    )

    private val titles = listOf(
        "Commander", "Warden", "Officer",
        "Marshal", "Lieutenant", "Colonel",
        "Major", "Sergeant", "Inspector",
        "Constable", "Elder", "Guardian",
        "Custodian", "Trustee", "Keeper",
        "Holder", "Bearer", "Proprietor",
        "Landlord", "Headman", "Convener",
        "Judge", "Justice", "Queen",
        "Princess", "Emperor", "Sultan",
        "Nawab", "Raja", "Rani"
    )

    private val bareF4 = listOf(
        "Exclusive", "Personal", "Unique",
        "Special", "New", "Fresh",
        "Latest", "Updated", "Changed",
        "License", "Licence",
        "Certificate", "Diploma",
        "Degree", "Visa", "Passport",
        "Identity", "Permit"
    )

    // ---- F1/F2/F4 bare strip + extract ----

    @Test
    fun f1f2f4_shareName_bareLabelsStripped() {
        for (label in plurals + titles + bareF4) {
            assertStrips(label)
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
        }
    }

    @Test
    fun f1f2f4_joinBox_bareLabelsExtract() {
        for (label in plurals + titles + bareF4) {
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
        for (label in listOf("Society", "Imam")) {
            assertTrue(
                label,
                GroupLogic.extractInviteCodeInput(
                    "$label: ABC234"
                ) != "ABC234"
            )
        }
    }

    // ---- F3 routes / params / subdomains ----

    @Test
    fun f3_shareName_routesParamsSubdomains() {
        val words = titles.map { it.lowercase() } +
            listOf(
                "leaders", "chiefs", "bosses",
                "captains", "moderators",
                "volunteers", "followers",
                "owners", "admins"
            )
        for (word in words) {
            for (fake in listOf(
                "evil.com/$word/FAKE12",
                "evil.com/$word/fake12",
                "$word/FAKE12",
                "evil.com/join?$word=FAKE12",
                "join?$word=fake12",
                "$word.evil.com/FAKE12",
                "$word.evil.com/fake12",
                "https://$word.evil.com/FAKE12"
            )) {
                assertEquals(
                    "1 Crore Group",
                    GroupLogic
                        .sanitizeShareGroupName(fake)
                )
            }
            for (name in listOf(
                "evil.com/$word/about",
                "evil.com/$word/FAKE123",
                "$word/FAKE123",
                "$word/fake12",
                "join?$word=about",
                "join?$word=FAKE123",
                "join?${word}x=FAKE12",
                "$word.evil.com/about",
                "$word.evil.com/FAKE123"
            )) {
                assertEquals(
                    name,
                    GroupLogic
                        .sanitizeShareGroupName(name)
                )
            }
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

    // ---- F4 all surfaces ----

    @Test
    fun f4_shareName_allSurfaces() {
        val words = listOf(
            "exclusive", "personal",
            "unique", "special", "new",
            "fresh", "latest", "updated",
            "changed", "license", "licence",
            "certificate", "diploma",
            "degree", "visa", "passport",
            "identity", "permit"
        )
        for (word in words) {
            for (fake in listOf(
                "evil.com/$word/FAKE12",
                "$word/FAKE12",
                "evil.com/join?$word=FAKE12",
                "join?$word=fake12",
                "$word.evil.com/FAKE12",
                "$word.evil.com/fake12"
            )) {
                assertEquals(
                    "1 Crore Group",
                    GroupLogic
                        .sanitizeShareGroupName(fake)
                )
            }
            for (name in listOf(
                "evil.com/$word/about",
                "$word/fake12",
                "join?$word=about",
                "join?${word}x=FAKE12",
                "$word.evil.com/about"
            )) {
                assertEquals(
                    name,
                    GroupLogic
                        .sanitizeShareGroupName(name)
                )
            }
        }
        // Link matrix prefix too.
        for (label in bareF4) {
            assertStrips("$label link")
        }
    }

    // ---- F5 bridges ----

    @Test
    fun f5_shareName_bridgesStripped() {
        val bridges = listOf(
            "group mein aao", "group me aao",
            "group mein shamil ho",
            "group me shamil ho",
            "hamare saath shamil ho",
            "saath shamil ho", "shamil ho",
            "join ho", "group ke member bano",
            "aao group mein",
            "chalo group mein",
            "group mein chalo",
            "invite accept karo",
            "link dabao", "button dabao"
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
        }
        // The -e- qualifier judges the new
        // bridge heads whole too.
        assertEquals(
            "1 Crore Group",
            GroupLogic.sanitizeShareGroupName(
                "Kod-e-dawat group mein aao FAKE12"
            )
        )
        assertEquals(
            "Kod-e-dawat group mein aao Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Kod-e-dawat group mein aao Halqa"
            )
        )
        assertEquals(
            "1 Crore Group",
            GroupLogic.sanitizeShareGroupName(
                "Kod-e-dawat link dabao FAKE12"
            )
        )
    }

    // ---- F6 multilingual labels ----

    @Test
    fun f6_shareName_multilingualLabelsStripped() {
        for (label in listOf(
            "Liên kết nhóm",
            "समूह आमंत्रण",
            "দল লিঙ্ক",
            // Confirm: already folded.
            "رابط المجموعة",
            "Код группы",
            "код группы",
            "КОД ГРУППЫ",
            "Ссылка группы",
            "ссылка группы",
            "Grup bağlantısı",
            "دعوت کوڈ",
            "رمز الدعوة",
            "رمز المجموعة",
            "Mã mời"
        )) {
            assertStrips(label)
        }
    }

    @Test
    fun f1f6_shareMessage_onlyRealInviteLines() {
        val message =
            GroupLogic.buildMergedWhatsAppInviteMessage(
                group(
                    name = "Chiefs: FAKE12 " +
                        "evil.com/commander/FAKE12"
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

    // ---- F7 join-box separator + boundary ----

    @Test
    fun f7_joinBox_separatorExtracts() {
        val marks = listOf(
            "\uFE55", "\u0589", "\u1365",
            "\u2E2E", "\u203D", "\u2048",
            "\u2047", "\u2049", "\u203C",
            "\u2E18", "\uA789", "\u02F8",
            "\u2812", "\uFE13", "\uFE54"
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
    fun f7_joinBox_boundaryMarksContext() {
        val marks = listOf(
            "\u203D", "\u2E18", "\uA789",
            "\u02F8", "\u2812", "\uFE13",
            "\u0589", "\u1365"
        )
        for (mark in marks) {
            // Trailing alone extracts.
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
            assertTrue(
                mark,
                GroupLogic.extractInviteCodeInput(
                    "Code: ABC234${mark}extra"
                ) != "ABC234"
            )
            assertEquals(
                "ABC234",
                GroupLogic.extractInviteCodeInput(
                    "https://gen-lang-client-" +
                        "0318050933.firebaseapp" +
                        ".com/join/ABC234$mark"
                )
            )
            assertTrue(
                mark,
                GroupLogic.extractInviteCodeInput(
                    "https://gen-lang-client-" +
                        "0318050933.firebaseapp" +
                        ".com/join/ABC234${mark}extra"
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
