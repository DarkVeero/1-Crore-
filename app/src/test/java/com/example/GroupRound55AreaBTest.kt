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
 * Round 55 Area B regression tests.
 * F1) A -e- qualifier in any form
 *     survived or was eaten as the
 *     token: kod-e-a/313/2026/X1/AB/
 *     NOOR/MADINA/nOor/al-noor/
 *     dar-ul-uloom/jamia-tul-madina/
 *     noor-e/noor's/noor123abc, and
 *     passcode/otp-e-noor; a legit
 *     kod-e-2noor circle was stripped
 *     to circle. The qualifier is now
 *     any alphanumeric compound judged
 *     whole; legit circle stays, and
 *     a split token Code: E-FAKE1
 *     still strips as the token.
 * F2) Label matrix prefix x noun:
 *     Joining/Invitation/Membership
 *     link/key/token/ID, Member ID,
 *     Share/Referral link, Dawat
 *     key/link/token, Entry token/
 *     link, Secret token, Access
 *     link, Auth token, Invite/Group/
 *     Entry/Access pass, Invite/Join/
 *     Group URL, plurals links/keys/
 *     IDs, glued Invitelink/JoinLink/
 *     InviteLink/GroupToken/AccessKey/
 *     InviteID/groupId, Invite I.D.,
 *     Code/Kod groups, Code for a
 *     group, PIN for group, OTP of
 *     group. Guards stay.
 * F3) Bridges Code below/is here,
 *     Kod neeche/raha/mil gaya/likho/
 *     dalo, Code enter karo, Kod
 *     number ye hai/no hai, الكود
 *     هو/التالي, کوڈ نیچے ہے/یہ والا
 *     ہے, कोड यह रहा/नीचे है.
 * F4) Labels كلمة المرور/الدخول,
 *     رمز سري, الكود السري, رابط
 *     المجموعة/الجروب/القروب, كود/
 *     رمز القروب, كود المجموعات/
 *     مجموعتنا, شفرة المجموعة/
 *     الدخول, معرف/رقم الجروب, كود/
 *     رمز العضوية, گروپ/جوائننگ لنک,
 *     انوائٹ کا لنک, شمولیت لنک, لینک
 *     دعوت/گروه, رمز گروه, گذرواژه,
 *     davet bağlantısı, grup şifresi,
 *     giriş/üyelik kodu, tautan
 *     undangan, kode grup, kata
 *     laluan/sandi, pautan jemputan,
 *     पासवर्ड, आमंत्रण लिंक,
 *     পাসওয়ার্ড, গ্রুপ লিংক, ਪਾਸਵਰਡ.
 * F5) URL invitation/FAKE, join-
 *     group/, join.html?code= (lower
 *     too), join.php?code=, join.evil
 *     .com/FAKE, group/, enter/,
 *     join?c=, join?kod=. Guards
 *     about/FAKE123 stay.
 * F6) Matrix/query join%3bparam%3b
 *     code=, join;param%3bcode=,
 *     join?param%26code= host/bare,
 *     join/%3bcode=, join%26code=,
 *     join?code=%3dFAKE. Disguise
 *     C O D E:, c.o.d.e:, Cyrillic
 *     Сode, Greek cοde, jοin.
 * Khas) Copy = POORA link, proven-
 *     published exact code only, chip
 *     "Invite link · CODE", clipboard-
 *     moment recheck, zero code-only.
 *     Landing/share/fold-collision/
 *     emoji owner-decision forms
 *     untouched.
 * Written, not run (per task instruction).
 */
class GroupRound55AreaBTest {

    private fun group(name: String) = GroupItem(
        id = "grp_r55b",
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

    // ---- F1 -e- qualifier any form ----

    @Test
    fun f1_shareName_eQualifierAnyForm() {
        for (qualifier in listOf(
            "kod-e-a",
            "kod-e-313",
            "kod-e-2026",
            "kod-e-X1",
            "kod-e-AB",
            "kod-e-NOOR",
            "kod-e-MADINA",
            "kod-e-nOor",
            "kod-e-al-noor",
            "kod-e-dar-ul-uloom",
            "kod-e-jamia-tul-madina",
            "kod-e-noor-e",
            "kod-e-noor's",
            "kod-e-noor123abc",
            "kod-e-2noor",
            "passcode-e-noor",
            "otp-e-noor",
            // Round 54 forms still strip
            "kod-e-noor",
            "kod-e-Islam",
            "invite-kod-e-Noor"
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
                "Halqa kod-e-al-noor: FAKE12"
            )
        )
        // A split token is no qualifier
        // and still strips as the token.
        for (fake in listOf(
            "Code: E-FAKE1",
            "Code:E-FAKE1",
            "Invite Code: FAKE-12"
        )) {
            assertEquals(
                "1 Crore Group",
                GroupLogic.sanitizeShareGroupName(fake)
            )
        }
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Code: E-FAKE1 Halqa"
            )
        )
    }

    // ---- F2 label matrix ----

    @Test
    fun f2_shareName_labelMatrixStripped() {
        for (prefix in listOf(
            "Joining",
            "Invitation",
            "Membership"
        )) {
            for (noun in listOf(
                "link",
                "key",
                "token",
                "ID"
            )) {
                assertStrips("$prefix $noun")
            }
        }
        for (label in listOf(
            "Member ID",
            "Share link",
            "Referral link",
            "Dawat key",
            "Dawat link",
            "Dawat token",
            "Entry token",
            "Entry link",
            "Secret token",
            "Access link",
            "Auth token",
            "Invite pass",
            "Group pass",
            "Entry pass",
            "Access pass",
            "Invite URL",
            "Join URL",
            "Group URL",
            // Plurals
            "Invite links",
            "Join links",
            "Group keys",
            "Access keys",
            "Invite IDs",
            "Group IDs",
            // Glued
            "Invitelink",
            "JoinLink",
            "InviteLink",
            "GroupToken",
            "AccessKey",
            "InviteID",
            "groupId",
            // I.D. and code-first forms
            "Invite I.D.",
            "Group I.D.",
            "Code groups",
            "Kod groups",
            "Code for a group",
            "Kod for a group",
            "PIN for group",
            "OTP of group",
            "Code of a group"
        )) {
            assertStrips(label)
        }
        for (name in listOf(
            "?invitelink=FAKE12",
            "?invite-link=FAKE12",
            "?auth-token=FAKE12",
            "invitelinked: FAKE12",
            "Joining link: well-known",
            "Durood Code Circle",
            "Membership Card Circle",
            "Share the Durood"
        )) {
            assertEquals(
                name,
                GroupLogic.sanitizeShareGroupName(name)
            )
        }
        // Round 62/63 Area B: Passwords plural is
        // a label now (see GroupRound54) — these
        // preserved guards are superseded. (This
        // test still fails earlier on the Invite
        // I.D. Circle over-strip, a real bug.)
        for (fake in listOf(
            "passwords: FAKE12",
            "Invite passwords: FAKE12"
        )) {
            assertEquals(
                "1 Crore Group",
                GroupLogic.sanitizeShareGroupName(fake)
            )
        }
    }

    // ---- F3 bridges ----

    @Test
    fun f3_shareName_bridgesStripped() {
        for (fake in listOf(
            "Code below FAKE12",
            "Code below: fake12",
            "Code is here FAKE12",
            "Kod neeche FAKE12",
            "Kod raha FAKE12",
            "Kod raha hai FAKE12",
            "Kod mil gaya FAKE12",
            "Kod likho FAKE12",
            "Kod dalo FAKE12",
            "Code enter karo FAKE12",
            "Kod number ye hai FAKE12",
            "Kod number no hai FAKE12",
            "Kod no hai FAKE12",
            // الكود هو / التالي
            "الكود هو FAKE12",
            "الكود التالي FAKE12",
            // کوڈ نیچے ہے / یہ والا ہے
            "کوڈ نیچے ہے FAKE12",
            "کوڈ یہ والا ہے FAKE12",
            "کوڈ نیچے ہے: fake12",
            // कोड यह रहा / नीचे है
            "कोड यह रहा FAKE12",
            "कोड नीचे है FAKE12",
            // Round 54 bridge still strips
            "Kod ye hai FAKE12"
        )) {
            assertEquals(
                "1 Crore Group",
                GroupLogic.sanitizeShareGroupName(fake)
            )
        }
        for (name in listOf(
            "Code below well-known",
            "Kod likho well-known",
            "Kod dalo well-known",
            "Code enter karo well-known",
            "الكود هو سرکل",
            "کوڈ نیچے ہے سرکل",
            "कोड यह रहा well-known"
        )) {
            assertEquals(
                name,
                GroupLogic.sanitizeShareGroupName(name)
            )
        }
    }

    // ---- F4 multilingual labels ----

    @Test
    fun f4_shareName_multilingualLabelsStripped() {
        for (label in listOf(
            "كلمة المرور",
            "كلمة الدخول",
            "رمز سري",
            "الكود السري",
            "رابط المجموعة",
            "رابط الجروب",
            "رابط القروب",
            "كود القروب",
            "رمز القروب",
            "كود المجموعات",
            "كود مجموعتنا",
            "شفرة المجموعة",
            "شفرة الدخول",
            "معرف الجروب",
            "رقم الجروب",
            "كود العضوية",
            "رمز العضوية",
            "گروپ لنک",
            "جوائننگ لنک",
            "انوائٹ کا لنک",
            "شمولیت لنک",
            "لینک دعوت",
            "لینک گروه",
            "رمز گروه",
            "گذرواژه",
            "davet bağlantısı",
            "grup şifresi",
            "giriş kodu",
            "üyelik kodu",
            "tautan undangan",
            "kode grup",
            "kata laluan",
            "kata sandi",
            "pautan jemputan",
            "पासवर्ड",
            "आमंत्रण लिंक",
            "পাসওয়ার্ড",
            "গ্রুপ লিংক",
            "ਪਾਸਵਰਡ"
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

    // ---- F5 URL routes ----

    @Test
    fun f5_shareName_urlRoutesStripped() {
        for (fake in listOf(
            "evil.com/invitation/FAKE12",
            "invitation/FAKE12",
            "evil.com/join-group/FAKE12",
            "join-group/FAKE12",
            "evil.com/join.html?code=FAKE12",
            "evil.com/join.html?code=fake12",
            "join.html?code=fake12",
            "evil.com/join.php?code=FAKE12",
            "join.php?code=fake12",
            "join.evil.com/FAKE12",
            "join.evil.com/fake12",
            "https://join.evil.com/FAKE12",
            "evil.com/group/FAKE12",
            "group/FAKE12",
            "evil.com/enter/FAKE12",
            "enter/FAKE12",
            "evil.com/join?c=FAKE12",
            "join?c=fake12",
            "evil.com/join?kod=FAKE12",
            "join?kod=fake12",
            // Round 54 route still strips
            "evil.com/join/FAKE12"
        )) {
            assertEquals(
                "1 Crore Group",
                GroupLogic.sanitizeShareGroupName(fake)
            )
        }
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Halqa evil.com/invitation/FAKE12"
            )
        )
    }

    @Test
    fun f5_shareName_legitPreserved() {
        for (name in listOf(
            "evil.com/about/FAKE12",
            "evil.com/invitation/about",
            "evil.com/invitation/FAKE123",
            "invitation/fake12",
            "join-group/fake12",
            "join.html?code=FAKE123",
            "join.html?code=about",
            "join.evil.com/about",
            "join.evil.com/FAKE123",
            "about.evil.com/FAKE12",
            "evil.com/group/about",
            "group/fake12",
            "enter/fake12",
            "join?x=FAKE12",
            "join?codec=FAKE12",
            "example.com/about?code=FAKE12"
        )) {
            assertEquals(
                name,
                GroupLogic.sanitizeShareGroupName(name)
            )
        }
    }

    // ---- F6 matrix/query + disguise ----

    @Test
    fun f6_shareName_matrixQueryStripped() {
        for (fake in listOf(
            "join%3bparam%3bcode=FAKE12",
            "evil.com/join%3bparam%3bcode=FAKE12",
            "join;param%3bcode=FAKE12",
            "evil.com/join;param%3bcode=FAKE12",
            "evil.com/join?param%26code=FAKE12",
            "join?param%26code=FAKE12",
            "join/%3bcode=FAKE12",
            "evil.com/join/%3bcode=FAKE12",
            "join%26code=FAKE12",
            "evil.com/join%26code=FAKE12",
            "join?code=%3dFAKE12",
            "evil.com/join?code=%3dFAKE12"
        )) {
            assertEquals(
                "1 Crore Group",
                GroupLogic.sanitizeShareGroupName(fake)
            )
        }
        for (name in listOf(
            "join%3bparam%3bcode=FAKE123",
            "join;param%3bcode=about",
            "join?param%26code=FAKE123",
            "join/%3bcode=about",
            "join%26code=FAKE123",
            "join?code=%3dFAKE123",
            "join?code=%3dabout",
            "example.com/about%3bcode=FAKE12"
        )) {
            assertEquals(
                name,
                GroupLogic.sanitizeShareGroupName(name)
            )
        }
    }

    @Test
    fun f6_shareName_disguisedLabelsStripped() {
        for (fake in listOf(
            "C O D E: FAKE12",
            "C O D E FAKE12",
            "c.o.d.e: FAKE12",
            "c.o.d.e: fake12",
            // Cyrillic Сode, Greek cοde, jοin
            "Сode: FAKE12",
            "cοde: FAKE12",
            "jοin FAKE12",
            "jοin: FAKE12",
            "jοin code: FAKE12",
            "evil.com/jοin/fake12"
        )) {
            assertEquals(
                "1 Crore Group",
                GroupLogic.sanitizeShareGroupName(fake)
            )
        }
        for (name in listOf(
            "C O D E circle",
            "c.o.d.e fake12",
            "Сode fake12",
            "cοde circle",
            "decode: FAKE12"
        )) {
            assertEquals(
                name,
                GroupLogic.sanitizeShareGroupName(name)
            )
        }
    }

    @Test
    fun f1f6_shareMessage_onlyRealInviteLines() {
        val message =
            GroupLogic.buildMergedWhatsAppInviteMessage(
                group(
                    name = "kod-e-al-noor: FAKE12 " +
                        "evil.com/invitation/FAKE12"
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
