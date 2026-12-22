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
 * Round 56 Area B regression tests.
 * F1) Label matrix: Invite/Group
 *     secret, Access/Join/Invite/
 *     Entry credential(s), Magic/
 *     Private/Direct/Deep/
 *     Registration/Hidden link,
 *     Activation/Security key, Gate
 *     pass, Room/Chat/Community/
 *     Channel/Enrolment link, Link
 *     for joining, Join us link,
 *     Codes for group, Code for
 *     joining the group. Secret link
 *     already stripped through the
 *     matrix; the earlier invite/
 *     join/group alternative fails
 *     its -e- qualifier tail on
 *     secret/credential and the
 *     matrix is reached on backtrack.
 * F2) Bridges Code is below, given/
 *     mentioned/written below,
 *     attached; Kod ye lo, note/use/
 *     type/istemal/save karo, likh
 *     lo, lagao; کوڈ یہ لو/نوٹ کرو/
 *     لکھ لو.
 * F3) URL routes joining/membership/
 *     register/signup/access/entry/
 *     gate/room/chat/community/g/i/
 *     r/ref/share/connect/welcome,
 *     params token/key/id/group/ref/
 *     access/pin, subdomains invite/
 *     joining/membership/access,
 *     bare joining/. Guards about/
 *     FAKE123 stay.
 * F4) Disguise fold: math bold,
 *     circled, small caps, accented
 *     ċöó, U+0501, ᴋod labels; math/
 *     circled/Nd-digit tokens
 *     (FAKE١٢, FAKE१२) strip with
 *     their label.
 * F5) Tamil குழு குறியீடு, رابط
 *     الدخول, معرف/رقم الدعوة,
 *     ممبرشپ لنک, pautan/tautan
 *     kumpulan, tautan grup, kode/
 *     kod akses.
 * Khas) Copy = POORA link, proven-
 *     published exact code only, chip
 *     "Invite link · CODE", clipboard-
 *     moment recheck, zero code-only.
 *     Landing/share/fold-collision
 *     owner-decision forms untouched.
 * Written, not run (per task instruction).
 */
class GroupRound56AreaBTest {

    private fun group(name: String) = GroupItem(
        id = "grp_r56b",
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
        // No code token / space-only
        // lowercase: legit name stays.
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

    // ---- F1 label matrix ----

    @Test
    fun f1_shareName_labelMatrixStripped() {
        for (label in listOf(
            "Invite secret",
            "Group secret",
            "Access credential",
            "Access credentials",
            "Join credential",
            "Join credentials",
            "Invite credential",
            "Invite credentials",
            "Entry credential",
            "Entry credentials",
            "Magic link",
            "Private link",
            "Direct link",
            "Deep link",
            "Registration link",
            "Hidden link",
            "Activation key",
            "Security key",
            "Gate pass",
            "Room link",
            "Chat link",
            "Community link",
            "Channel link",
            "Enrolment link",
            "Enrollment link",
            "Link for joining",
            "Join us link",
            "Codes for group",
            "Code for joining the group",
            // Already stripped before
            // this round, same matrix.
            "Secret link"
        )) {
            assertStrips(label)
        }
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Halqa Magic link: FAKE12"
            )
        )
        for (name in listOf(
            "?invite-secret=FAKE12",
            "?magic-link=FAKE12",
            "Magic linkage: FAKE12",
            "Secret linkage: FAKE12",
            "Gatekeeper: FAKE12",
            "Deep link: well-known",
            "Private Durood Circle",
            "Secret Durood Circle",
            "Durood Code Circle"
        )) {
            assertEquals(
                name,
                GroupLogic.sanitizeShareGroupName(name)
            )
        }
        // Round 61 Area B: bare Secretary is a
        // label in its own right now — the old
        // preserved guard is superseded.
        assertEquals(
            "1 Crore Group",
            GroupLogic.sanitizeShareGroupName(
                "Secretary: FAKE12"
            )
        )
    }

    // ---- F2 bridges ----

    @Test
    fun f2_shareName_bridgesStripped() {
        for (fake in listOf(
            "Code is below FAKE12",
            "Code given below FAKE12",
            "Code mentioned below FAKE12",
            "Code written below FAKE12",
            "Code is given below FAKE12",
            "Code attached FAKE12",
            "Code is attached FAKE12",
            "Code attached: FAKE12",
            "Kod ye lo FAKE12",
            "Kod ye lo: fake12",
            "Kod note karo FAKE12",
            "Kod likh lo FAKE12",
            "Kod use karo FAKE12",
            "Kod lagao FAKE12",
            "Kod type karo FAKE12",
            "Kod istemal karo FAKE12",
            "Kod save karo FAKE12",
            // کوڈ یہ لو / نوٹ کرو / لکھ لو
            "کوڈ یہ لو FAKE12",
            "کوڈ نوٹ کرو FAKE12",
            "کوڈ لکھ لو FAKE12",
            // Round 55 bridge still strips
            "Code below FAKE12"
        )) {
            assertEquals(
                "1 Crore Group",
                GroupLogic.sanitizeShareGroupName(fake)
            )
        }
        for (name in listOf(
            "Code is below well-known",
            "Code attached Halqa",
            "Code written below Halqa",
            "Kod ye lo well-known",
            "Kod lagao Halqa",
            "کوڈ یہ لو سرکل"
        )) {
            assertEquals(
                name,
                GroupLogic.sanitizeShareGroupName(name)
            )
        }
    }

    // ---- F3 URL routes ----

    @Test
    fun f3_shareName_urlRoutesStripped() {
        for (route in listOf(
            "joining", "membership", "register",
            "signup", "access", "entry", "gate",
            "room", "chat", "community", "g",
            "i", "r", "ref", "share", "connect",
            "welcome"
        )) {
            for (fake in listOf(
                "evil.com/$route/FAKE12",
                "evil.com/$route/fake12",
                "$route/FAKE12"
            )) {
                assertEquals(
                    "1 Crore Group",
                    GroupLogic.sanitizeShareGroupName(fake)
                )
            }
            for (name in listOf(
                "$route/fake12",
                "evil.com/$route/about",
                "evil.com/$route/FAKE123",
                "$route/FAKE123"
            )) {
                assertEquals(
                    name,
                    GroupLogic.sanitizeShareGroupName(name)
                )
            }
        }
        for (param in listOf(
            "token", "key", "id", "group",
            "ref", "access", "pin"
        )) {
            for (fake in listOf(
                "evil.com/join?$param=FAKE12",
                "join?$param=fake12"
            )) {
                assertEquals(
                    "1 Crore Group",
                    GroupLogic.sanitizeShareGroupName(fake)
                )
            }
            for (name in listOf(
                "join?$param=about",
                "join?$param=FAKE123",
                "join?${param}x=FAKE12"
            )) {
                assertEquals(
                    name,
                    GroupLogic.sanitizeShareGroupName(name)
                )
            }
        }
        for (sub in listOf(
            "invite", "joining",
            "membership", "access"
        )) {
            for (fake in listOf(
                "$sub.evil.com/FAKE12",
                "$sub.evil.com/fake12",
                "https://$sub.evil.com/FAKE12"
            )) {
                assertEquals(
                    "1 Crore Group",
                    GroupLogic.sanitizeShareGroupName(fake)
                )
            }
            for (name in listOf(
                "$sub.evil.com/about",
                "$sub.evil.com/FAKE123"
            )) {
                assertEquals(
                    name,
                    GroupLogic.sanitizeShareGroupName(name)
                )
            }
        }
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Halqa evil.com/room/FAKE12"
            )
        )
        for (name in listOf(
            "evil.com/about/FAKE12",
            "about/FAKE12",
            "about.evil.com/FAKE12",
            "evil.com/about?token=FAKE12",
            "join?grouping=FAKE12",
            "join?reference=FAKE12",
            "join?accessory=FAKE12",
            "joining/fake12",
            "joining/about"
        )) {
            assertEquals(
                name,
                GroupLogic.sanitizeShareGroupName(name)
            )
        }
        // Round 62 Area B F4: identity rides as a
        // code param name on every surface — the
        // old preserved guard is superseded.
        assertEquals(
            "1 Crore Group",
            GroupLogic.sanitizeShareGroupName(
                "join?identity=FAKE12"
            )
        )
    }

    // ---- F4 disguise fold ----

    @Test
    fun f4_shareName_disguisedLabelsAndTokensStripped() {
        for (fake in listOf(
            // Math bold Code / Kod
            "\uD835\uDC02\uD835\uDC28" +
                "\uD835\uDC1D\uD835\uDC1E: FAKE12",
            "\uD835\uDC0A\uD835\uDC28" +
                "\uD835\uDC1D: FAKE12",
            // Circled, small caps
            "Ⓒⓞⓓⓔ: FAKE12",
            "ⓚⓞⓓ: FAKE12",
            "ᴄᴏᴅᴇ: FAKE12",
            "ᴋᴏᴅ: FAKE12",
            "ᴋod: FAKE12",
            "ᴋod FAKE12",
            // Accented, U+0501
            "ċode: FAKE12",
            "cöde: FAKE12",
            "códe: FAKE12",
            "codë: FAKE12",
            "ċödë: FAKE12",
            "coԁe: FAKE12",
            // Math / circled / Nd tokens
            "Code: \uD835\uDC05\uD835\uDC00" +
                "\uD835\uDC0A\uD835\uDC04" +
                "\uD835\uDFCF\uD835\uDFD0",
            "Code \uD835\uDC05\uD835\uDC00" +
                "\uD835\uDC0A\uD835\uDC04" +
                "\uD835\uDFCF\uD835\uDFD0",
            "Code: ⒻⒶⓀⒺ①②",
            "Code ⒻⒶⓀⒺ①②",
            "Code: FAKE١٢",
            "Code FAKE١٢",
            "Code: FAKE१२",
            "Code FAKE१२",
            // Label and token disguised
            "\uD835\uDC02\uD835\uDC28" +
                "\uD835\uDC1D\uD835\uDC1E: " +
                "\uD835\uDC05\uD835\uDC00" +
                "\uD835\uDC0A\uD835\uDC04" +
                "\uD835\uDFCF\uD835\uDFD0"
        )) {
            assertEquals(
                "1 Crore Group",
                GroupLogic.sanitizeShareGroupName(fake)
            )
        }
        // The surrogate pair cuts whole:
        // no low surrogate left standing.
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Code: \uD835\uDC05\uD835\uDC00" +
                    "\uD835\uDC0A\uD835\uDC04" +
                    "\uD835\uDFCF\uD835\uDFD0 Halqa"
            )
        )
        for (name in listOf(
            "ᴄᴏᴅᴇ circle",
            "ᴄᴏᴅᴇ fake12",
            "Ⓒⓞⓓⓔ fake12",
            "ċode circle",
            "ċode fake12",
            "coԁe fake12",
            "Code fake١٢",
            "Code fake१२",
            "Code: FAKE١٢٣"
        )) {
            assertEquals(
                name,
                GroupLogic.sanitizeShareGroupName(name)
            )
        }
    }

    // ---- F5 multilingual labels ----

    @Test
    fun f5_shareName_multilingualLabelsStripped() {
        for (label in listOf(
            "குழு குறியீடு",
            "رابط الدخول",
            "معرف الدعوة",
            "رقم الدعوة",
            "ممبرشپ لنک",
            "pautan kumpulan",
            "tautan kumpulan",
            "tautan grup",
            "pautan grup",
            "kode akses",
            "kod akses"
        )) {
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
                "$label سرکل",
                "$label fake12"
            )) {
                assertEquals(
                    name,
                    GroupLogic.sanitizeShareGroupName(name)
                )
            }
        }
    }

    @Test
    fun f1f5_shareMessage_onlyRealInviteLines() {
        val message =
            GroupLogic.buildMergedWhatsAppInviteMessage(
                group(
                    name = "Magic link: FAKE12 " +
                        "evil.com/room/FAKE12"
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
        // Clipboard-moment membership/code
        // recheck: zero code-only copy,
        // exact code only.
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
