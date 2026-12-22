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
 * Round 54 Area B regression tests.
 * F1) A hyphen -e- qualifier with a
 *     short / titlecase / digit word or
 *     a separator run survived or was
 *     eaten as the token with the real
 *     fake left: kod-e-noor / -nabi /
 *     -ali, code-e-deen, kod-e-Madina,
 *     invite-kod-e-Noor, kod-e-dawat-e-
 *     noor, kod-e-dawat2, kod-e-Islam,
 *     kod--e--dawat, kod-e--dawat,
 *     kod__e__dawat, kod–e–dawat,
 *     kod:e:dawat. The qualifier is now
 *     any word form between separator
 *     runs, judged whole; a legit
 *     "kod-e-Islam circle" stays.
 * F2) Code-first qualifier phrases
 *     survived: Code/Kod group, Code
 *     dawat, Kod for group, Code/Invite
 *     code of group, PIN/OTP group;
 *     Arabic كود/رمز المجموعة, كود
 *     الجروب, شفرة الانضمام, الشفرة,
 *     كلمة السر, رمز المرور, رابط
 *     الدعوة/الانضمام, معرف/رقم
 *     المجموعة, رمز الدخول للمجموعة;
 *     Urdu/Persian انوائٹ/جوائن/دعوت
 *     لنک, پاس ورڈ, گروپ آئی ڈی, کد
 *     گروه/عضویت, رمز عبور, کد ورود,
 *     شناسه گروه.
 * F3) Access/Entry/Secret key, Invite/
 *     Join/Group/Access token, Password/
 *     Group password/Passphrase/Pass
 *     phrase, Invite/Join/Group link,
 *     Invite/Joining ID, the Kod hai ye /
 *     is this / Code is this / Kod no /
 *     کوڈ یہ رہا / कोड ये है / ਕੋਡ ਇਹ ਹੈ /
 *     কোড এটি bridges, katılım/grup kodu,
 *     kode undangan, kod kumpulan.
 * F4) A matrix encoded code param
 *     survived: join%3bcode=, join;code
 *     %3d, join%3bcode%3d, join?code%3d,
 *     join;param?code%3d; and an empty
 *     matrix segment join/;param/,
 *     join/%3bparam/. Guards about /
 *     FAKE123 / fullwidth stay.
 * Khas) Copy = POORA link, proven-
 *     published exact code only, chip
 *     "Invite link · CODE", clipboard-
 *     moment recheck, zero code-only.
 *     Landing/share owner-decision
 *     forms untouched.
 * Written, not run (per task instruction).
 */
class GroupRound54AreaBTest {

    private fun group(name: String) = GroupItem(
        id = "grp_r54b",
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

    // ---- F1 -e- qualifier any word form ----

    @Test
    fun f1_shareName_eQualifierAnyWordForm() {
        for (qualifier in listOf(
            "kod-e-noor",
            "kod-e-nabi",
            "kod-e-ali",
            "code-e-deen",
            "kod-e-Madina",
            "invite-kod-e-Noor",
            "kod-e-dawat-e-noor",
            "kod-e-dawat2",
            "kod-e-Islam",
            "kod--e--dawat",
            "kod-e--dawat",
            "kod__e__dawat",
            "kod\u2013e\u2013dawat",
            "kod:e:dawat",
            // Round 53 forms still strip
            "kod-e-dawat",
            "code-e-dawat",
            "invite-kod-e-dawat"
        )) {
            for (fake in listOf(
                "$qualifier: FAKE12",
                "$qualifier FAKE12",
                "$qualifier: fake12"
            )) {
                assertEquals(
                    "1 Crore Group",
                    GroupLogic.sanitizeShareGroupName(fake)
                )
            }
            // Legit qualifier name, no code
            // token: stays byte-identical.
            for (name in listOf(
                "$qualifier circle",
                "$qualifier fake12"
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
                "Halqa kod-e-noor: FAKE12"
            )
        )
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "kod-e-Islam: FAKE12 Halqa"
            )
        )
        // An uppercase split token is no
        // word form and still strips.
        for (fake in listOf(
            "Code: E-FAKE1",
            "Code: FAKE-12",
            "Invite Code: FAKE-12",
            "Join FAKE-12"
        )) {
            assertEquals(
                "1 Crore Group",
                GroupLogic.sanitizeShareGroupName(fake)
            )
        }
        assertEquals(
            "Kod: well-known",
            GroupLogic.sanitizeShareGroupName(
                "Kod: well-known"
            )
        )
    }

    // ---- F2 code-first qualifier ----

    @Test
    fun f2_shareName_codeFirstQualifierStripped() {
        for (label in listOf(
            "Code group",
            "Kod group",
            "Code dawat",
            "Kod dawat",
            "Kod for group",
            "Code for group",
            "Code of group",
            "Invite code of group",
            "PIN group",
            "OTP group"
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
                "$label Circle",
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
    fun f2_shareName_arabicUrduPersianStripped() {
        // Escapes pin the exact codepoints:
        // كود المجموعة, رمز المجموعة,
        // كود الجروب, شفرة الانضمام,
        // الشفرة, كلمة السر, رمز المرور,
        // رابط الدعوة, رابط الانضمام,
        // معرف المجموعة, رقم المجموعة,
        // رمز الدخول للمجموعة, انوائٹ لنک,
        // جوائن لنک, دعوت لنک, پاس ورڈ,
        // گروپ آئی ڈی, کد گروه, کد عضویت,
        // رمز عبور, کد ورود, شناسه گروه.
        val labels = listOf(
            "\u0643\u0648\u062f \u0627\u0644\u0645\u062c\u0645\u0648\u0639\u0629",
            "\u0631\u0645\u0632 \u0627\u0644\u0645\u062c\u0645\u0648\u0639\u0629",
            "\u0643\u0648\u062f \u0627\u0644\u062c\u0631\u0648\u0628",
            "\u0634\u0641\u0631\u0629 \u0627\u0644\u0627\u0646\u0636\u0645\u0627\u0645",
            "\u0627\u0644\u0634\u0641\u0631\u0629",
            "\u0643\u0644\u0645\u0629 \u0627\u0644\u0633\u0631",
            "\u0631\u0645\u0632 \u0627\u0644\u0645\u0631\u0648\u0631",
            "\u0631\u0627\u0628\u0637 \u0627\u0644\u062f\u0639\u0648\u0629",
            "\u0631\u0627\u0628\u0637 \u0627\u0644\u0627\u0646\u0636\u0645\u0627\u0645",
            "\u0645\u0639\u0631\u0641 \u0627\u0644\u0645\u062c\u0645\u0648\u0639\u0629",
            "\u0631\u0642\u0645 \u0627\u0644\u0645\u062c\u0645\u0648\u0639\u0629",
            "\u0631\u0645\u0632 \u0627\u0644\u062f\u062e\u0648\u0644 \u0644\u0644\u0645\u062c\u0645\u0648\u0639\u0629",
            "\u0627\u0646\u0648\u0627\u0626\u0679 \u0644\u0646\u06a9",
            "\u062c\u0648\u0627\u0626\u0646 \u0644\u0646\u06a9",
            "\u062f\u0639\u0648\u062a \u0644\u0646\u06a9",
            "\u067e\u0627\u0633 \u0648\u0631\u0688",
            "\u06af\u0631\u0648\u067e \u0622\u0626\u06cc \u0688\u06cc",
            "\u06a9\u062f \u06af\u0631\u0648\u0647",
            "\u06a9\u062f \u0639\u0636\u0648\u06cc\u062a",
            "\u0631\u0645\u0632 \u0639\u0628\u0648\u0631",
            "\u06a9\u062f \u0648\u0631\u0648\u062f",
            "\u0634\u0646\u0627\u0633\u0647 \u06af\u0631\u0648\u0647"
        )
        for (label in labels) {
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
                "$label \u0633\u0631\u06a9\u0644",
                "$label fake12"
            )) {
                assertEquals(
                    name,
                    GroupLogic.sanitizeShareGroupName(name)
                )
            }
        }
    }

    // ---- F3 key / token / password / link / id ----

    @Test
    fun f3_shareName_keyTokenPasswordLinkIdStripped() {
        for (label in listOf(
            "Access key",
            "Entry key",
            "Secret key",
            "Invite token",
            "Join token",
            "Group token",
            "Access token",
            "Password",
            "Group password",
            "Passphrase",
            "Pass phrase",
            "Invite link",
            "Join link",
            "Group link",
            "Invite ID",
            "Joining ID",
            "katılım kodu",
            "grup kodu",
            "kode undangan",
            "kod kumpulan"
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
                "$label Circle",
                "$label fake12"
            )) {
                assertEquals(
                    name,
                    GroupLogic.sanitizeShareGroupName(name)
                )
            }
        }
        for (name in listOf(
            "?password=FAKE12",
            "?token=FAKE12",
            "Password: well-known",
            "Group link: well-known",
            "Access key circle",
            "Durood Code Circle"
        )) {
            assertEquals(
                name,
                GroupLogic.sanitizeShareGroupName(name)
            )
        }
        // Round 62/63 Area B: the Passwords plural
        // is a label in its own right now — the
        // old preserved guard is superseded.
        assertEquals(
            "1 Crore Group",
            GroupLogic.sanitizeShareGroupName(
                "passwords: FAKE12"
            )
        )
    }

    @Test
    fun f3_shareName_bridgesStripped() {
        for (fake in listOf(
            "Kod hai ye FAKE12",
            "Kod hai ye: FAKE12",
            "Kod is this FAKE12",
            "Code is this FAKE12",
            "Kod no FAKE12",
            "Kod no. FAKE12",
            "Code no FAKE12",
            // کوڈ یہ رہا, कोड ये है,
            // ਕੋਡ ਇਹ ਹੈ, কোড এটি
            "\u06a9\u0648\u0688 \u06cc\u06c1 " +
                "\u0631\u06c1\u0627 FAKE12",
            "\u06a9\u0648\u0688 \u06cc\u06c1 " +
                "\u0631\u06c1\u0627: fake12",
            "\u0915\u094b\u0921 \u092f\u0947 " +
                "\u0939\u0948 FAKE12",
            "\u0915\u094b\u0921 \u092f\u0947 " +
                "\u0939\u0948: fake12",
            "\u0a15\u0a4b\u0a21 \u0a07\u0a39 " +
                "\u0a39\u0a48 FAKE12",
            "\u0a15\u0a4b\u0a21 \u0a07\u0a39 " +
                "\u0a39\u0a48: fake12",
            "\u0995\u09cb\u09a1 \u098f\u099f\u09bf FAKE12",
            "\u0995\u09cb\u09a1 \u098f\u099f\u09bf: fake12",
            // Round 53 bridge still strips
            "Kod ye hai FAKE12"
        )) {
            assertEquals(
                "1 Crore Group",
                GroupLogic.sanitizeShareGroupName(fake)
            )
        }
        for (name in listOf(
            "Kod hai ye well-known",
            "Kod is this well-known",
            "Kod no well-known",
            "Code notes circle",
            "Kod North Circle",
            // کوڈ یہ رہا سرکل
            "\u06a9\u0648\u0688 \u06cc\u06c1 " +
                "\u0631\u06c1\u0627 " +
                "\u0633\u0631\u06a9\u0644"
        )) {
            assertEquals(
                name,
                GroupLogic.sanitizeShareGroupName(name)
            )
        }
    }

    // ---- F4 matrix encoded code param ----

    @Test
    fun f4_shareName_matrixEncodedCodeParamStripped() {
        for (fake in listOf(
            "evil.com/join%3bcode=FAKE12",
            "join%3bcode=FAKE12",
            "evil.com/join;code%3dFAKE12",
            "join;code%3dFAKE12",
            "evil.com/join%3bcode%3dFAKE12",
            "join%3bcode%3dFAKE12",
            "evil.com/join?code%3dFAKE12",
            "join?code%3dFAKE12",
            "https://evil.com/join?code%3dFAKE12",
            "evil.com/join;param?code%3dFAKE12",
            "join;param?code%3dFAKE12",
            "onecrore://join%3bcode=FAKE12",
            "onecrore://join?code%3dFAKE12",
            "evil.com/join/;param/FAKE12",
            "join/;param/FAKE12",
            "evil.com/join/%3bparam/FAKE12",
            "join/%3bparam/FAKE12",
            "https://evil.com/join/;param/FAKE12",
            // Round 53 forms still strip
            "evil.com/join;param/FAKE12",
            "evil.com/join?code=FAKE12"
        )) {
            assertEquals(
                "1 Crore Group",
                GroupLogic.sanitizeShareGroupName(fake)
            )
        }
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Halqa evil.com/join%3bcode=FAKE12"
            )
        )
    }

    @Test
    fun f4_shareName_legitPreserved() {
        for (name in listOf(
            "evil.com/join;code=about",
            "evil.com/join%3bcode=FAKE123",
            "join;code%3dFAKE123",
            "evil.com/join?code%3dFAKE123",
            "evil.com/join/;param/about",
            "evil.com/join/;param/FAKE123",
            "evil.com/join/%3bparam/FAKE123",
            "join/;param/about",
            "join/;param/fake12",
            "join/%3bparam/fake12",
            "evil.com/join/;param/well-known",
            "example.com/about;code=FAKE12",
            "example.com/join;param/about",
            // Fullwidth token on an encoded
            // route is no ASCII code shape.
            "evil.com/join%3bcode=" +
                "\uFF26\uFF21\uFF2B\uFF25" +
                "\uFF11\uFF12",
            "evil.com/join/;param/" +
                "\uFF26\uFF21\uFF2B\uFF25" +
                "\uFF11\uFF12",
            "join/;param/" +
                "\uFF26\uFF21\uFF2B\uFF25" +
                "\uFF11\uFF12"
        )) {
            assertEquals(
                name,
                GroupLogic.sanitizeShareGroupName(name)
            )
        }
    }

    @Test
    fun f1f4_shareMessage_onlyRealInviteLines() {
        val message =
            GroupLogic.buildMergedWhatsAppInviteMessage(
                group(
                    name = "kod-e-noor: FAKE12 " +
                        "evil.com/join%3bcode=FAKE12"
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
