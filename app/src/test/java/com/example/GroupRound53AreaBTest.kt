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
 * Round 53 Area B regression tests.
 * F1) A matrix param on the join segment
 *     survived: evil.com/join;param/FAKE12,
 *     join;jsessionid=xyz/, join%3b/,
 *     join%3bparam/, the https query form,
 *     onecrore://join;param/ and the bare
 *     join;param/ route. The join segment
 *     now takes an optional ;matrix / %3b
 *     tail everywhere (host, bare, query);
 *     example.com/join;param/about and a
 *     seven-alphanumeric FAKE123 stay.
 * F2) Label forms survived: الكود /
 *     الرمز / الْكُود with glued ال,
 *     bare رمز, رمز الدخول / كود
 *     الدخول / شفرة الدعوة, Persian کد /
 *     کد دعوت / کد‌دعوت, کوڈِ شمولیت /
 *     کوڈ برائے شمولیت, کوڈ براے دعوت
 *     and رمز دعوت / رمزِ دعوت.
 * F3) OTP / Passkey / Group ID / Join
 *     key, Code for joining / Invite code
 *     for group, the Kod ye hai bridge,
 *     कोड नंबर / ਕੋਡ ਨੰਬਰ / কোড নম্বর,
 *     Pashto کوډ دی, Sindhi ڪوڊ آهي,
 *     davet kodu, kod jemputan, nukta
 *     क़ोड (U+093C folds in the label
 *     view), Sinhala කෝඩ්, Thai โค้ด.
 * F4) A hyphen izafat qualifier ate the
 *     token: kod-e-dawat: FAKE12 matched
 *     kod + the token e-dawat and left the
 *     real FAKE12; code-e-dawat and
 *     invite-kod-e-dawat the same. The
 *     -e- qualifier phrase is judged whole
 *     before the token, so the real fake
 *     strips too.
 * Khas) Copy = POORA link, proven-published
 *     exact code only, chip "Invite link ·
 *     CODE", clipboard-moment recheck.
 *     Landing/share owner-decision forms
 *     untouched. Fold-collision PIN 123456
 *     / Kod 2026AB: OWNER-DECISION PENDING,
 *     current strip behavior kept as-is.
 * Written, not run (per task instruction).
 */
class GroupRound53AreaBTest {

    private fun group(name: String) = GroupItem(
        id = "grp_r53b",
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

    // ---- F1 matrix param on join segment ----

    @Test
    fun f1_shareName_matrixJoinSegmentStripped() {
        for (fake in listOf(
            "evil.com/join;param/FAKE12",
            "evil.com/join;jsessionid=xyz/FAKE12",
            "join;jsessionid=xyz/FAKE12",
            "evil.com/join%3b/FAKE12",
            "join%3b/FAKE12",
            "evil.com/join%3bparam/FAKE12",
            "join%3bparam/FAKE12",
            "https://evil.com/join;param?code=FAKE12",
            "https://evil.com/join;param/FAKE12",
            "onecrore://join;param/FAKE12",
            "onecrore://join;param?code=FAKE12",
            "join;param/FAKE12",
            "join;param?code=FAKE12",
            "join;param/?code=FAKE12",
            "evil.com/join;param/?code=FAKE12",
            "evil.com/join;param/fake12",
            "www.evil.com/join;param/FAKE12",
            "evil.com/foo/join;param/FAKE12",
            "evil.com/join;param/%2e/FAKE12",
            "evil.com/join;a;b/FAKE12",
            "join;param%2fFAKE12",
            "join;param%3fcode=FAKE12",
            "evil.com/join;param/FAKE12/path",
            "join;param/FAKE12/path",
            "https://evil.com/join;param?x=1&code=FAKE12",
            "JOIN;param/FAKE12",
            "evil.com/JOIN;param/fake12",
            "join;;param/FAKE12",
            "join/FAKE12/path",
            "join/FAKE12.html",
            // Round 52 forms still strip
            "evil.com/join%2fFAKE12",
            "evil.com/join/%2e;/FAKE12",
            "evil.com/join/FAKE12",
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
                "Halqa evil.com/join;param/FAKE12"
            )
        )
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "evil.com/join;param/FAKE12 Halqa"
            )
        )
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Halqa join;param/FAKE12"
            )
        )
    }

    @Test
    fun f1_shareName_legitPreserved() {
        for (name in listOf(
            "example.com/join;param/about",
            "evil.com/join;param/FAKE123",
            "join;param/FAKE123",
            "example.com/join;param/well-known",
            "example.com/about;param/FAKE12",
            "example.com/joinery;param/FAKE12",
            "example.com/notjoin;param/FAKE12",
            "join;param/fake12",
            "join;param/about",
            "join/FAKE12-34",
            "join;param/FAKE12-34",
            "join/fake12/path",
            // Round 52 guards still stay
            "example.com/about%2fFAKE12",
            "evil.com/join/%252e/FAKE12",
            "evil.com/join/well-known",
            "evil.com/join/FAKE123",
            "evil.com/join/foo/FAKE12",
            "evil.com/join/%2e;FAKE12",
            "join/fake12",
            "joinery%2fFAKE12"
        )) {
            assertEquals(
                name,
                GroupLogic.sanitizeShareGroupName(name)
            )
        }
    }

    // ---- F2 Arabic / Urdu / Persian labels ----

    @Test
    fun f2_shareName_arabicUrduPersianStripped() {
        // Escapes pin the exact codepoints:
        // الكود, الرمز, الْكُود, bare رمز,
        // رمز الدخول, كود الدخول,
        // شفرة الدعوة, کد, کد دعوت,
        // کد‌دعوت (ZWNJ), کوڈِ شمولیت,
        // کوڈ برائے شمولیت, کوڈ براے دعوت,
        // رمز دعوت, رمزِ دعوت.
        val labels = listOf(
            "\u0627\u0644\u0643\u0648\u062f",
            "\u0627\u0644\u0631\u0645\u0632",
            "\u0627\u0644\u0652\u0643\u064F\u0648\u062f",
            "\u0631\u0645\u0632",
            "\u0631\u0645\u0632 " +
                "\u0627\u0644\u062f\u062e\u0648\u0644",
            "\u0643\u0648\u062f " +
                "\u0627\u0644\u062f\u062e\u0648\u0644",
            "\u0634\u0641\u0631\u0629 " +
                "\u0627\u0644\u062f\u0639\u0648\u0629",
            "\u06a9\u062f",
            "\u06a9\u062f \u062f\u0639\u0648\u062a",
            "\u06a9\u062f\u200c\u062f\u0639\u0648\u062a",
            "\u06a9\u0648\u0688\u0650 " +
                "\u0634\u0645\u0648\u0644\u06cc\u062a",
            "\u06a9\u0648\u0688 " +
                "\u0628\u0631\u0627\u0626\u06d2 " +
                "\u0634\u0645\u0648\u0644\u06cc\u062a",
            "\u06a9\u0648\u0688 " +
                "\u0628\u0631\u0627\u06d2 " +
                "\u062f\u0639\u0648\u062a",
            "\u06a9\u0648\u0688 " +
                "\u0628\u0631\u0627\u0626\u06d2 " +
                "\u062f\u0639\u0648\u062a",
            "\u0631\u0645\u0632 \u062f\u0639\u0648\u062a",
            "\u0631\u0645\u0632\u0650 " +
                "\u062f\u0639\u0648\u062a",
            // والكود, الكود الدعوة,
            // الرمز الدعوة, برائے شمولیت
            "\u0648\u0627\u0644\u0643\u0648\u062f",
            "\u0627\u0644\u0643\u0648\u062f " +
                "\u0627\u0644\u062f\u0639\u0648\u0629",
            "\u0627\u0644\u0631\u0645\u0632 " +
                "\u0627\u0644\u062f\u0639\u0648\u0629",
            "\u0628\u0631\u0627\u0626\u06d2 " +
                "\u0634\u0645\u0648\u0644\u06cc\u062a"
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
        assertEquals(
            "\u062d\u0644\u0642\u0647",
            GroupLogic.sanitizeShareGroupName(
                "\u062d\u0644\u0642\u0647 " +
                    "\u0631\u0645\u0632 " +
                    "\u062f\u0639\u0648\u062a: FAKE12"
            )
        )
        for (name in listOf(
            "?\u0631\u0645\u0632=FAKE12",
            "?\u06a9\u062f=FAKE12",
            // رمز سرکل / رمز الدعوة سرکل
            "\u0631\u0645\u0632 \u0633\u0631\u06a9\u0644",
            "\u0631\u0645\u0632 " +
                "\u0627\u0644\u062f\u0639\u0648\u0629 " +
                "\u0633\u0631\u06a9\u0644",
            // کوڈنگ: FAKE12 glued word
            "\u06a9\u0648\u0688\u0646\u06af: FAKE12"
        )) {
            assertEquals(
                name,
                GroupLogic.sanitizeShareGroupName(name)
            )
        }
    }

    // ---- F3 OTP / key / bridges / scripts ----

    @Test
    fun f3_shareName_otpKeyPhraseStripped() {
        for (label in listOf(
            "OTP",
            "Passkey",
            "Pass key",
            "Pass-key",
            "Group ID",
            "Group Id",
            "Group-ID",
            "Join key",
            "Join-key",
            "Invite key",
            "Joining code",
            "Code for joining",
            "Invite code for group",
            "davet kodu",
            "Davet kodu",
            "kod jemputan",
            "Kod jemputan",
            // Sinhala කෝඩ්, Thai โค้ด,
            // nukta क़ोड (U+093C fold)
            "\u0d9a\u0ddd\u0da9\u0dca",
            "\u0e42\u0e04\u0e49\u0e14",
            "\u0915\u093c\u094b\u0921"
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
        for (fake in listOf(
            "OTP=FAKE12",
            "OTP code: FAKE12",
            "Passkey code FAKE12",
            "Group ID code: FAKE12",
            "Join key code: FAKE12",
            "Group OTP FAKE12",
            "Invite passkey: FAKE12",
            "Group code: FAKE12",
            "Group code FAKE12",
            "Code for joining is FAKE12",
            "Invite code for group is FAKE12"
        )) {
            assertEquals(
                "1 Crore Group",
                GroupLogic.sanitizeShareGroupName(fake)
            )
        }
        for (name in listOf(
            "?otp=FAKE12",
            "?passkey=FAKE12",
            "?code=FAKE12",
            "OTP: well-known",
            "Group ID: well-known",
            "OTP code circle",
            "OTP code fake12",
            "Group code circle",
            "code fake12",
            "Durood Code Circle"
        )) {
            assertEquals(
                name,
                GroupLogic.sanitizeShareGroupName(name)
            )
        }
    }

    @Test
    fun f3_shareName_bridgesStripped() {
        for (fake in listOf(
            "Kod ye hai FAKE12",
            "Kod ye hai: FAKE12",
            "Kod yeh hai FAKE12",
            "Kod ye raha FAKE12",
            "Code ye hai FAKE12",
            "Code hai FAKE12",
            "Code number FAKE12",
            "Codes ye hai FAKE12",
            "kod jemputan ialah FAKE12",
            // कोड नंबर, ਕੋਡ ਨੰਬਰ, কোড নম্বর
            "\u0915\u094b\u0921 " +
                "\u0928\u0902\u092c\u0930 FAKE12",
            "\u0915\u094b\u0921 " +
                "\u0928\u0902\u092c\u0930: fake12",
            "\u0a15\u0a4b\u0a21 " +
                "\u0a28\u0a70\u0a2c\u0a30 FAKE12",
            "\u0995\u09cb\u09a1 " +
                "\u09a8\u09ae\u09cd\u09ac\u09b0 FAKE12",
            // کوډ دی (Pashto), ڪوڊ آهي (Sindhi)
            "\u06a9\u0648\u0689 \u062f\u06cc FAKE12",
            "\u06a9\u0648\u0689 \u062f\u06cc: fake12",
            "\u06aa\u0648\u068a " +
                "\u0622\u0647\u064a FAKE12",
            "\u06aa\u0648\u068a " +
                "\u0622\u0647\u064a: fake12"
        )) {
            assertEquals(
                "1 Crore Group",
                GroupLogic.sanitizeShareGroupName(fake)
            )
        }
        for (name in listOf(
            "Kod ye hai well-known",
            "Kod ye hai FAKE123",
            // कोड नंबर सरकल, کوډ دی سرکل
            "\u0915\u094b\u0921 " +
                "\u0928\u0902\u092c\u0930 " +
                "\u0938\u0930\u0915\u0932",
            "\u06a9\u0648\u0689 \u062f\u06cc " +
                "\u0633\u0631\u06a9\u0644"
        )) {
            assertEquals(
                name,
                GroupLogic.sanitizeShareGroupName(name)
            )
        }
    }

    // ---- F4 hyphen qualifier ----

    @Test
    fun f4_shareName_eQualifierJudgedWhole() {
        for (fake in listOf(
            "kod-e-dawat: FAKE12",
            "code-e-dawat: FAKE12",
            "invite-kod-e-dawat: FAKE12",
            "kod-e-dawat FAKE12",
            "code-e-dawat FAKE12",
            "invite-kod-e-dawat FAKE12",
            "kod-e-dawat: fake12",
            "KOD-E-DAWAT: FAKE12",
            "Code-E-Dawat: FAKE12",
            "invite-code-e-dawat: FAKE12",
            "kod e dawat FAKE12",
            "code e dawat FAKE12",
            "CODE E DAWAT FAKE12",
            "kod-e-group: FAKE12",
            "pin-e-dawat: FAKE12",
            "kod-e-dawat hai FAKE12",
            "invite-e-dawat: FAKE12",
            "kod-e-dawat-e-group: FAKE12",
            "kod_e_dawat: FAKE12",
            "kod.e.dawat: FAKE12",
            "dawat-e-kod: FAKE12",
            "group-e-kod: FAKE12"
        )) {
            assertEquals(
                "1 Crore Group",
                GroupLogic.sanitizeShareGroupName(fake)
            )
        }
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Halqa kod-e-dawat: FAKE12"
            )
        )
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "kod-e-dawat: FAKE12 Halqa"
            )
        )
        for (name in listOf(
            "kod-e-dawat circle",
            "kod-e-dawat fake12",
            "code-e-dawat circle",
            "kod_e_dawat circle",
            "Kod: well-known"
        )) {
            assertEquals(
                name,
                GroupLogic.sanitizeShareGroupName(name)
            )
        }
        // Split-token forms are not qualifiers:
        // a colon delimiter keeps e-abcde a
        // token, and an uppercase split token
        // is never a qualifier word.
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
    }

    @Test
    fun f1f4_shareMessage_onlyRealInviteLines() {
        val message =
            GroupLogic.buildMergedWhatsAppInviteMessage(
                group(
                    name = "kod-e-dawat: FAKE12 " +
                        "evil.com/join;param/FAKE12"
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

    // OWNER-DECISION PENDING: the PIN/kod
    // fold-collision is kept as-is — a PIN /
    // kod word with a code-shaped token
    // strips, even when the token reads as
    // a plain number. Do not special-case
    // until the owner decides otherwise.
    @Test
    fun foldCollision_ownerDecisionKeptAsIs() {
        assertEquals(
            "1 Crore Group",
            GroupLogic.sanitizeShareGroupName(
                "PIN 123456"
            )
        )
        assertEquals(
            "1 Crore Group",
            GroupLogic.sanitizeShareGroupName(
                "Kod 2026AB"
            )
        )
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
        // Clipboard-moment membership/code recheck:
        // zero code-only copy, exact code only.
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
