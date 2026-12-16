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
 * Round 52 Area B regression tests.
 * F1) Invite-code label variants survived
 *     the share name: Roman Kod / Invite
 *     kod / Join kod / Dawat kod / Group
 *     kod, airaab and tatweel and ZWNJ
 *     disguises of کوڈ, Arabic كود
 *     الانضمام / رمز الدعوة / رمز
 *     الانضمام, Urdu کوڈ برائے دعوت,
 *     Pashto کوډ, Sindhi ڪوڊ, Punjabi
 *     ਕੋਡ, Hindi कोड, fullwidth Code and
 *     ZWSP-split code, Passcode and PIN.
 *     The label match now runs on a folded
 *     view (airaab/tatweel/Cf dropped,
 *     fullwidth and script variants folded)
 *     and cuts the matched spans from the
 *     original name, under the same guard
 *     as before: no code token, space-only
 *     lowercase, glued کوڈنگ / بارکوڈ and
 *     a ?label= param all stay.
 * F2) Encoded route separators and matrix
 *     dot segments survived: join%2f /
 *     %2fjoin%2f / join%5c / join%3fcode=,
 *     join/%2e%2f, join/%2e;/ and %2e%3b
 *     matrix forms. Route separators now
 *     accept the encoded forms wherever
 *     the literal / \ ? ride, and a dot
 *     segment takes an optional ;matrix /
 *     %3b tail; double-encoding, unicode
 *     dots and non-join URLs stay.
 * Khas) Copy = POORA link, proven-published
 *     exact code only, chip "Invite link ·
 *     CODE", clipboard-moment recheck.
 * Written, not run (per task instruction).
 */
class GroupRound52AreaBTest {

    private fun group(name: String) = GroupItem(
        id = "grp_r52b",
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

    // ---- F1 label variants ----

    @Test
    fun f1_shareName_romanKodPasscodePinStripped() {
        for (fake in listOf(
            "Kod: FAKE12",
            "Kod FAKE12",
            "Invite kod FAKE12",
            "Invite kod: FAKE12",
            "Join kod: FAKE12",
            "Join kod FAKE12",
            "Dawat kod FAKE12",
            "Dawat kod: FAKE12",
            "Group kod FAKE12",
            "Group kod: FAKE12",
            "Kod: fake12",
            "Kod hai FAKE12",
            "Kod number FAKE12",
            "Kod=FAKE12",
            "Kod|FAKE12",
            "Passcode: FAKE12",
            "Passcode FAKE12",
            "Pass code: FAKE12",
            "Pass-code: FAKE12",
            "Passcode=FAKE12",
            "Invite passcode: FAKE12",
            "PIN: FAKE12",
            "PIN FAKE12",
            "Pin: fake12",
            "PIN=FAKE12",
            "Group PIN FAKE12",
            "PIN number: FAKE12"
        )) {
            assertEquals(
                "1 Crore Group",
                GroupLogic.sanitizeShareGroupName(fake)
            )
        }
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Halqa Kod: FAKE12"
            )
        )
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Kod: FAKE12 Halqa"
            )
        )
    }

    @Test
    fun f1_shareName_disguisedUrduArabicStripped() {
        for (fake in listOf(
            // کُوڈ: airaab
            "ک\u064Fوڈ: FAKE12",
            // كُود: airaab
            "ك\u064Fود: FAKE12",
            // کوڈِ دعوت: izafat
            "کوڈ\u0650 دعوت: FAKE12",
            "کوڈ دعوت FAKE12",
            // ZWNJ inside the label
            "کو\u200Cڈ: FAKE12",
            // کــوڈ: tatweel
            "ک\u0640\u0640وڈ: FAKE12",
            // رَمْزُ الدَّعْوَةِ: full airaab
            "ر\u064Eم\u0652ز\u064F " +
                "الد\u0651\u064Eع\u0652و\u064Eة\u0650: FAKE12",
            // دعوتِ کوڈ
            "دعوت\u0650 کوڈ FAKE12",
            // دَعْوَت کوڈ
            "د\u064Eع\u0652و\u064Eت کوڈ FAKE12",
            // رمــز الدعوة: tatweel
            "رم\u0640\u0640ز الدعوة: FAKE12",
            "كود الانضمام: FAKE12",
            "كود الانضمام FAKE12",
            "رمز الدعوة: FAKE12",
            "رمز الدعوة FAKE12",
            "رمز الانضمام: FAKE12",
            "رمز الانضمام FAKE12",
            "کوڈ برائے دعوت: FAKE12",
            "کوڈ برائے دعوت FAKE12",
            "دعوة كود FAKE12",
            "كود الدعوة FAKE12",
            // Pashto / Sindhi spellings
            "کوډ: FAKE12",
            "کوډ FAKE12",
            "ڪوڊ: FAKE12",
            "ڪوڊ FAKE12",
            // Round 51 forms still strip
            "کوڈ: FAKE12",
            "دعوت کوڈ FAKE12",
            "کوڈ FAKE12",
            "کوڈ=FAKE12",
            "دعوت\u200Cکوڈ FAKE12",
            "دعوتکوڈ FAKE12",
            "انوائٹ کوڈ FAKE12",
            "دعوت کا کوڈ FAKE12",
            "کوڈ ہے FAKE12",
            "کوڈ نمبر FAKE12",
            "کوڈ: fake12",
            "كود: FAKE12",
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
                "حلقه رمز الدعوة: FAKE12"
            )
        )
    }

    @Test
    fun f1_shareName_indicFullwidthZwspStripped() {
        for (fake in listOf(
            "ਕੋਡ: FAKE12",
            "ਕੋਡ FAKE12",
            "कोड: FAKE12",
            "कोड FAKE12",
            "कोड है FAKE12",
            "কোড: FAKE12",
            "કોડ: FAKE12",
            "କୋଡ: FAKE12",
            "కోడ్: FAKE12",
            "ಕೋಡ್: FAKE12",
            "കോഡ്: FAKE12",
            "கோட்: FAKE12",
            // Ｃｏｄｅ:
            "\uFF23\uFF4F\uFF44\uFF45\uFF1A FAKE12",
            // ＣＯＤＥ
            "\uFF23\uFF2F\uFF24\uFF25 FAKE12",
            // Ｋｏｄ:
            "\uFF2B\uFF4F\uFF44\uFF1A FAKE12",
            // ＰＩＮ:
            "\uFF30\uFF29\uFF2E\uFF1A FAKE12",
            // ZWSP inside the label word
            "co\u200Bde: FAKE12",
            "co\u200Bde FAKE12",
            "k\u200Bod: FAKE12",
            "pass\u200Bcode: FAKE12",
            // Fullwidth code token
            "Code: \uFF26\uFF21\uFF2B\uFF25\uFF11\uFF12",
            "Kod: \uFF26\uFF21\uFF2B\uFF25\uFF11\uFF12"
        )) {
            assertEquals(
                "1 Crore Group",
                GroupLogic.sanitizeShareGroupName(fake)
            )
        }
    }

    @Test
    fun f1_shareName_legitPreserved() {
        for (name in listOf(
            "Kod Circle",
            "PIN Circle",
            "Passcode Circle",
            "Invite kod circle",
            "Group kod circle",
            "Kod fake12",
            "Invite kod fake12",
            "PIN fake12",
            "Passcode fake12",
            "Kod: well-known",
            "PIN: well-known",
            "Kod FAKE12-34",
            "PIN FAKE123",
            "کوڈ سرکل",
            "دعوت کوڈ سرکل",
            "کوڈ fake12",
            "کوڈنگ سرکل",
            "کوڈنگ: FAKE12",
            "بارکوڈ سرکل",
            "کوڈ: well-known",
            "کوڈ ہے سرکل",
            "کوڈ نمبر سرکل",
            "دعوت سرکل",
            "رمز سرکل",
            "رمز الدعوة سرکل",
            "कोड सरکل",
            "ਕੋਡ سرکل",
            "?کوڈ=FAKE12",
            "?kod=FAKE12",
            "?pin=FAKE12",
            "?passcode=FAKE12",
            "&kod=FAKE12",
            "#pin=FAKE12",
            ";kod=FAKE12",
            "/kod=FAKE12",
            "example.com/about?kod=FAKE12",
            "example.com/about?کوڈ=FAKE12",
            // ？ｃｏｄｅ＝FAKE12 fullwidth param
            "\uFF1F\uFF43\uFF4F\uFF44\uFF45" +
                "\uFF1DFAKE12",
            "Durood Code Circle",
            "Join Durood Group",
            "Invite Code Study Circle",
            "decode: FAKE12",
            "Halqa Durood"
        )) {
            assertEquals(
                name,
                GroupLogic.sanitizeShareGroupName(name)
            )
        }
    }

    // ---- F2 encoded separator / matrix dot ----

    @Test
    fun f2_shareName_encodedSeparatorStripped() {
        for (fake in listOf(
            "evil.com/join%2fFAKE12",
            "evil.com/join%2FFAKE12",
            "evil.com%2fjoin%2fFAKE12",
            "evil.com%5cjoin%5cFAKE12",
            "join%5cFAKE12",
            "join%2fFAKE12",
            "evil.com/join%5cFAKE12",
            "evil.com\\join\\FAKE12",
            "evil.com/join\\FAKE12",
            "join%3fcode=FAKE12",
            "evil.com/join%3fcode=FAKE12",
            "evil.com/join%3Fcode=FAKE12",
            "evil.com/join/%3fcode=FAKE12",
            "evil.com/join%2f%3fcode=FAKE12",
            "evil.com/join%3fx=1&code=FAKE12",
            "join%3fx=1;code=FAKE12",
            "evil.com/join%23code=FAKE12",
            "https://evil.com/join%2fFAKE12",
            "https://evil.com%2fjoin%2fFAKE12",
            "onecrore://join%2fFAKE12",
            "onecrore://join%3fcode=FAKE12",
            "evil.com/foo%2fjoin%2fFAKE12",
            "evil.com%2ffoo%2fjoin%2fFAKE12",
            "www.evil.com/join%2fFAKE12",
            "evil.com:8080%2fjoin%2fFAKE12",
            "evil.com./join%2fFAKE12",
            "evil.com/join%2ffake12",
            "evil.com/join%2fFAKE12/path",
            "gen-lang-client-0318050933" +
                ".firebaseapp.com%2fjoin%2fFAKE12"
        )) {
            assertEquals(
                "1 Crore Group",
                GroupLogic.sanitizeShareGroupName(fake)
            )
        }
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Halqa evil.com/join%2fFAKE12"
            )
        )
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "evil.com%2fjoin%2fFAKE12 Halqa"
            )
        )
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Halqa join%5cFAKE12"
            )
        )
    }

    @Test
    fun f2_shareName_matrixDotSegmentStripped() {
        for (fake in listOf(
            "evil.com/join/%2e%2fFAKE12",
            "join/%2e%2fFAKE12",
            "evil.com/join/%2e%5cFAKE12",
            "evil.com/join/%2e;/FAKE12",
            "join/%2e;/FAKE12",
            "evil.com/join/%2e;param/FAKE12",
            "evil.com/join/%2e%3b/FAKE12",
            "evil.com/join/%2e%3bparam/FAKE12",
            "evil.com/join/%2e%3bparam%2fFAKE12",
            "evil.com/join/.;/FAKE12",
            "evil.com/join/.;param/FAKE12",
            "evil.com/join/..;/FAKE12",
            "evil.com/join/%2e%2e;/FAKE12",
            "evil.com/%2e;/join/FAKE12",
            "evil.com/%2e%3b/join/FAKE12",
            "evil.com/join/%2e;/?code=FAKE12",
            "evil.com/join/%2e;param?code=FAKE12",
            // Round 51 forms still strip
            "evil.com/join/%2e/FAKE12",
            "evil.com/join/FAKE12",
            "evil.com/join?code=FAKE12",
            "evil.com/%2e/join/FAKE12",
            "onecrore://join/%2e/FAKE12"
        )) {
            assertEquals(
                "1 Crore Group",
                GroupLogic.sanitizeShareGroupName(fake)
            )
        }
    }

    @Test
    fun f2_shareName_legitPreserved() {
        for (name in listOf(
            "example.com/about%2fFAKE12",
            "example.com/about%5cFAKE12",
            "example.com/about%3fcode=FAKE12",
            "example.com/about?code=FAKE12",
            "example.com/joinery%2fFAKE12",
            "example.com/notjoin%2fFAKE12",
            "evil.com/join/%252e/FAKE12",
            "evil.com/join%252fFAKE12",
            "evil.com/join/%2e%2e%2e/FAKE12",
            "evil.com/join/%2e%2e%2e?code=FAKE12",
            "evil.com/join/。/FAKE12",
            "evil.com/join/․/FAKE12",
            "example.com/%2e/about",
            "example.com/./about",
            "evil.com/join/well-known",
            "evil.com/join%2fwell-known",
            "evil.com/join/%2e/well-known",
            "evil.com/join/FAKE123",
            "evil.com/join/foo/FAKE12",
            "evil.com/join/%2e;FAKE12",
            "example.com/join%2fabout",
            "join/fake12",
            "join%2ffake12",
            "ajoin%2fFAKE12",
            "joinery%2fFAKE12",
            "Halqa 。 Durood"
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
                    name = "Kod: FAKE12 " +
                        "evil.com/join%2fFAKE12"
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
