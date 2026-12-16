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
 * Round 58 Area B regression tests.
 * F1) Labels Instant/Quick/Fast/Easy/
 *     Simple/Open/Public/Main/Primary/
 *     Final/Real/Actual/Valid/Active/
 *     Live/Current/Working/Ready/
 *     Premium/Pro/Plus/Extra/Another/
 *     Second/Other/Alternate/
 *     Alternative/Backup/Reserve/
 *     Emergency/Temporary/Temp/
 *     Permanent/Lifetime/Free/Limited/
 *     Unlimited/Restricted/Protected/
 *     Locked/Secure/Safe/Trusted/
 *     Verified/Approved/Authorized/
 *     Team/Family/Friends/Circle/
 *     Halqa/Majlis/Jamaat/Mehfil/
 *     Sangat/Durood/Zikr/Salam link
 *     (community words link-noun only,
 *     so "Halqa Code:" keeps Halqa);
 *     nouns Invite/Group/Access coupon,
 *     Invite/Group/Join number, Invite
 *     no, Group/Join entry, Group/
 *     Invite access/membership/joining,
 *     Group/Invite/Join QR, Invite/
 *     Group scan, Tap here, Click link,
 *     Press here, Use this link, Your
 *     link, Invite/Group invite, Tap
 *     to join.
 * F2) Bridges Code mentioned above /
 *     given here / written here /
 *     provided here / shared below /
 *     shared here / sent below /
 *     enclosed / attached here / for
 *     you / for everyone / is ready /
 *     ready hai; Kod share/forward/
 *     send karo, save kar lo, copy/
 *     paste karna, daal lena, enter
 *     karna (hai), use/istemal kar
 *     lena, ye wala hai, yahi/yehi
 *     hai, sirf/bas/to ye hai, share/
 *     send kar raha hu, mil jayega,
 *     lagana/likhna/daalna hai, Code
 *     share karo.
 * F3) Routes/params/subdomains vip/
 *     guest/visitor/exclusive/personal/
 *     unique/special/official/new/
 *     fresh/latest/updated/changed/
 *     coupon/qr/scan/tap/open/start/
 *     download/app/circle/team/majlis/
 *     jamaat/durood/zikr/salam/signin/
 *     sign-in/joinus/joinme/join-team/
 *     invite-me/get-started/subscribe/
 *     premium/instant/secure/verified/
 *     active/live; params also promo/
 *     gift/reward/bonus/halqa/dawat/
 *     login/onboarding/redeem/claim/
 *     verify/confirm/enrol/enroll/
 *     admission/referral/refer, plurals,
 *     public/main/primary/valid/
 *     working/ready, otp host form,
 *     join?join= bare; subdomains also
 *     confirm/enrol/enroll, plurals,
 *     code/kod/pin/otp/token/key/id.
 * F4) Disguise fold parenthesized
 *     supplementary 🄒🄞🄓🄔, dingbat
 *     digits FAKE➀➁, circled-11
 *     FAKE⓫, Roman FAKEⅫ, full-stop
 *     FAKE🄁🄂, halfwidth ｺｰﾄﾞ,
 *     letterlike Codℯ / Invite ℒink,
 *     IPA ɡroup / ʃhare, lunate ϲode,
 *     Cyrillic ѕhare, Latin Extended
 *     Additional coḍe/codẹ/lịnk,
 *     dotless ı, eth coðe, Armenian
 *     cօde/codե, Coptic cⲟde/codⲉ,
 *     Cherokee Ꮯode, Arabic
 *     presentation ﻛﻮﺩ, Kelvin Kod,
 *     long-s ſhare.
 * F5) Multilingual enlace de
 *     invitación / enlace del grupo /
 *     código del grupo, lien
 *     d'invitation / code du groupe,
 *     Einladungslink / Gruppenlink /
 *     Zugangscode / Beitrittscode,
 *     link de convite / código do
 *     grupo, 邀请链接 / 群链接 /
 *     入群码 / 加群码, 招待リンク /
 *     グループコード, 초대 링크 /
 *     그룹 코드, davet/grup linki,
 *     รหัสเชิญ / ลิงก์เชิญ /
 *     รหัสกลุ่ม, அழைப்பு இணைப்பு,
 *     निमंत्रण लिंक, ਸੱਦਾ ਲਿੰਕ,
 *     આમંત્રણ લિંક.
 * F6) Join-box boundary @ ! | \ ' "
 *     < ` ^ $ * ( [ , ) = 。 · – …
 *     context-split (#frag/?query path,
 *     &param/#frag query legit); legit
 *     label extraction Code:/Kod:/
 *     Group code:/Invite link:/Join:.
 * F7) Rules creator-arm membership
 *     check is in firestore.test.js.
 * Khas) Copy = POORA link, proven-
 *     published exact code only, chip
 *     "Invite link · CODE", clipboard-
 *     moment recheck, zero code-only.
 *     Landing/share owner-decision
 *     forms untouched.
 * Written, not run (per task instruction).
 */
class GroupRound58AreaBTest {

    private fun group(name: String) = GroupItem(
        id = "grp_r58b",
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

    // ---- F1 labels ----

    @Test
    fun f1_shareName_labelsStripped() {
        for (prefix in listOf(
            "Instant", "Quick", "Fast",
            "Easy", "Simple", "Open",
            "Public", "Main", "Primary",
            "Final", "Real", "Actual",
            "Valid", "Active", "Live",
            "Current", "Working", "Ready",
            "Premium", "Pro", "Plus",
            "Extra", "Another", "Second",
            "Other", "Alternate",
            "Alternative", "Backup",
            "Reserve", "Emergency",
            "Temporary", "Temp",
            "Permanent", "Lifetime",
            "Free", "Limited",
            "Unlimited", "Restricted",
            "Protected", "Locked",
            "Secure", "Safe", "Trusted",
            "Verified", "Approved",
            "Authorized", "Team",
            "Family", "Friends",
            "Circle", "Halqa", "Majlis",
            "Jamaat", "Mehfil", "Sangat",
            "Durood", "Zikr", "Salam"
        )) {
            assertStrips("$prefix link")
        }
        for (label in listOf(
            "Invite coupon",
            "Group coupon",
            "Access coupon",
            "Invite number",
            "Group number",
            "Join number",
            "Invite no",
            "Group entry",
            "Join entry",
            "Group access",
            "Invite access",
            "Group membership",
            "Invite membership",
            "Group joining",
            "Invite joining",
            "Group QR",
            "Invite QR",
            "Join QR",
            "Invite scan",
            "Group scan",
            "Tap here",
            "Click link",
            "Press here",
            "Use this link",
            "Your link",
            "Invite invite",
            "Group invite",
            "Tap to join"
        )) {
            assertStrips(label)
        }
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Halqa Instant link: FAKE12"
            )
        )
        // Community words ride with the
        // link noun only: a legit name
        // word before a code label stays.
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Halqa Code: FAKE12"
            )
        )
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Halqa Invite Code: FAKE12"
            )
        )
        for (name in listOf(
            "?instant-link=FAKE12",
            "Pro linkage: FAKE12",
            "Main code Circle",
            "Team ticket fake12",
            "Tap hereabouts: FAKE12",
            "Your linkage: FAKE12",
            "Durood Circle"
        )) {
            assertEquals(
                name,
                GroupLogic.sanitizeShareGroupName(name)
            )
        }
    }

    // ---- F2 bridges ----

    @Test
    fun f2_shareName_bridgesStripped() {
        for (bridge in listOf(
            "Code mentioned above",
            "Code given here",
            "Code written here",
            "Code provided here",
            "Code shared below",
            "Code shared here",
            "Code sent below",
            "Code enclosed",
            "Code attached here",
            "Code for you",
            "Code for everyone",
            "Code is ready",
            "Code ready hai",
            "Kod share karo",
            "Kod forward karo",
            "Kod send karo",
            "Kod save kar lo",
            "Kod copy karna",
            "Kod paste karna",
            "Kod daal lena",
            "Kod enter karna",
            "Kod use kar lena",
            "Kod istemal kar lena",
            "Kod ye wala hai",
            "Kod yahi hai",
            "Kod yehi hai",
            "Kod sirf ye hai",
            "Kod bas ye hai",
            "Kod to ye hai",
            "Kod share kar raha hu",
            "Kod send kar raha hu",
            "Kod mil jayega",
            "Kod lagana hai",
            "Kod likhna hai",
            "Kod daalna hai",
            "Kod enter karna hai",
            "Code share karo",
            // Earlier bridges still strip.
            "Kod bhej raha hai",
            "Code copy kar lo",
            "Code note kar lo",
            "Code save karo"
        )) {
            assertEquals(
                "1 Crore Group",
                GroupLogic.sanitizeShareGroupName(
                    "$bridge: FAKE12"
                )
            )
            assertEquals(
                "1 Crore Group",
                GroupLogic.sanitizeShareGroupName(
                    "$bridge FAKE12"
                )
            )
            assertEquals(
                "1 Crore Group",
                GroupLogic.sanitizeShareGroupName(
                    "$bridge: fake12"
                )
            )
            assertEquals(
                "$bridge Halqa",
                GroupLogic.sanitizeShareGroupName(
                    "$bridge Halqa"
                )
            )
        }
    }

    // ---- F3 routes / params / subdomains ----

    private val routes = listOf(
        "vip", "guest", "visitor",
        "exclusive", "personal",
        "unique", "special", "official",
        "new", "fresh", "latest",
        "updated", "changed", "coupon",
        "qr", "scan", "tap", "open",
        "start", "download", "app",
        "circle", "team", "majlis",
        "jamaat", "durood", "zikr",
        "salam", "signin", "sign-in",
        "joinus", "joinme", "join-team",
        "invite-me", "get-started",
        "subscribe", "premium",
        "instant", "secure", "verified",
        "active", "live"
    )

    @Test
    fun f3_shareName_urlRoutesStripped() {
        for (route in routes) {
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
        for (name in listOf(
            "evil.com/about/FAKE12",
            "about/FAKE12"
        )) {
            assertEquals(
                name,
                GroupLogic.sanitizeShareGroupName(name)
            )
        }
    }

    @Test
    fun f3_shareName_urlParamsStripped() {
        val params = routes + listOf(
            "promo", "gift", "reward",
            "bonus", "halqa", "dawat",
            "login", "onboarding",
            "redeem", "claim", "verify",
            "confirm", "enrol", "enroll",
            "admission", "referral",
            "refer", "members", "groups",
            "rooms", "chats", "channels",
            "communities", "gates",
            "entries", "joins",
            "invitations", "registers",
            "signups", "welcomes",
            "connects", "shares", "refs",
            "memberships", "public",
            "main", "primary", "valid",
            "working", "ready", "otp",
            "join"
        )
        for (param in params) {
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
        // The host otp form and the bare
        // join?join= form that rode whole.
        assertEquals(
            "1 Crore Group",
            GroupLogic.sanitizeShareGroupName(
                "evil.com/join?otp=FAKE12"
            )
        )
        assertEquals(
            "1 Crore Group",
            GroupLogic.sanitizeShareGroupName(
                "join?join=fake12"
            )
        )
    }

    @Test
    fun f3_shareName_urlSubdomainsStripped() {
        val subs = (routes + listOf(
            "confirm", "enrol", "enroll",
            "members", "groups", "rooms",
            "chats", "channels",
            "communities", "gates",
            "entries", "joins",
            "invitations", "registers",
            "signups", "welcomes",
            "connects", "shares", "refs",
            "memberships", "code", "kod",
            "pin", "otp", "token", "key",
            "id"
        )).distinct()
        for (sub in subs) {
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
            "about.evil.com/FAKE12",
            GroupLogic.sanitizeShareGroupName(
                "about.evil.com/FAKE12"
            )
        )
    }

    // ---- F4 disguise fold ----

    @Test
    fun f4_shareName_disguisedLabelsAndTokensStripped() {
        for (label in listOf(
            // Parenthesized supplementary,
            // halfwidth katakana, letterlike,
            // IPA, lunate sigma, Cyrillic,
            // Latin Extended Additional,
            // dotless ı, eth, Armenian,
            // Coptic, Cherokee, Arabic
            // presentation, Kelvin, long-s.
            "🄒🄞🄓🄔",
            "ｺｰﾄﾞ",
            "コード",
            "Codℯ",
            "Invite ℒink",
            "ɡroup link",
            "ʃhare link",
            "ϲode",
            "ѕhare link",
            "coḍe",
            "codẹ",
            "invite lịnk",
            "invıte link",
            "invite lınk",
            "coðe",
            "cօde",
            "codե",
            "cⲟde",
            "codⲉ",
            "Ꮯode",
            "ﻛﻮﺩ",
            "Kod",
            "ſhare link"
        )) {
            assertStrips(label)
        }
        for (token in listOf(
            // Dingbat digits, circled-11,
            // Roman numeral, full-stop
            // supplementary digits.
            "FAKE➀➁",
            "FAKE⓫",
            "FAKEⅫ",
            "FAKE🄁🄂"
        )) {
            assertEquals(
                "1 Crore Group",
                GroupLogic.sanitizeShareGroupName(
                    "Code: $token"
                )
            )
            assertEquals(
                "1 Crore Group",
                GroupLogic.sanitizeShareGroupName(
                    "Code $token"
                )
            )
            assertEquals(
                "Code: ${token}3",
                GroupLogic.sanitizeShareGroupName(
                    "Code: ${token}3"
                )
            )
        }
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Code: FAKE➀➁ Halqa"
            )
        )
    }

    // ---- F5 multilingual labels ----

    @Test
    fun f5_shareName_multilingualLabelsStripped() {
        for (label in listOf(
            "enlace de invitación",
            "enlace del grupo",
            "código del grupo",
            "lien d'invitation",
            "code du groupe",
            "Einladungslink",
            "Gruppenlink",
            "Zugangscode",
            "Beitrittscode",
            "link de convite",
            "código do grupo",
            "邀请链接",
            "群链接",
            "入群码",
            "加群码",
            "招待リンク",
            "グループコード",
            "초대 링크",
            "그룹 코드",
            "davet linki",
            "grup linki",
            "รหัสเชิญ",
            "ลิงก์เชิญ",
            "รหัสกลุ่ม",
            "அழைப்பு இணைப்பு",
            "निमंत्रण लिंक",
            "ਸੱਦਾ ਲਿੰਕ",
            "આમંત્રણ લિંક"
        )) {
            assertStrips(label)
        }
    }

    @Test
    fun f1f5_shareMessage_onlyRealInviteLines() {
        val message =
            GroupLogic.buildMergedWhatsAppInviteMessage(
                group(
                    name = "Instant link: FAKE12 " +
                        "evil.com/vip/FAKE12"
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

    // ---- F6 join-box boundary + labels ----

    @Test
    fun f6_joinBox_boundaryContextSplit() {
        val host =
            "https://gen-lang-client-0318050933" +
                ".firebaseapp.com"
        // Genuine forms still extract,
        // #frag / ?query on a path and
        // &param / #frag on a query
        // included.
        for (input in listOf(
            "$host/join/ABC234",
            "$host/join/ABC234#frag",
            "$host/join/ABC234?x=1",
            "$host/join?code=ABC234",
            "$host/join?code=ABC234&x=1",
            "$host/join?code=ABC234#frag",
            "onecrore://join/ABC234",
            "Invite Code: ABC234",
            "ABC234",
            "($host/join/ABC234)",
            "$host/join/ABC234, join karo",
            "Invite Code: ABC234)"
        )) {
            assertEquals(
                "ABC234",
                GroupLogic.extractInviteCodeInput(input)
            )
        }
        // The widened boundary set rejects
        // on path, query, scheme and
        // label alike, exactly as the
        // landing page / InviteLink reject
        // the whole value.
        for (suffix in listOf(
            "@extra", "!extra", "|extra",
            "\\extra", "'extra", "\"extra",
            "<extra", "`extra", "^extra",
            "\$extra", "*extra", "(extra",
            "[extra", ",extra", ")extra",
            "=extra", "。extra", "·extra",
            "–extra", "…extra",
            ".json", ";extra", "+extra",
            "_extra", "~extra", ":extra"
        )) {
            for (input in listOf(
                "$host/join/ABC234$suffix",
                "$host/join?code=ABC234$suffix",
                "onecrore://join/ABC234$suffix",
                "onecrore://join?code=ABC234$suffix",
                "Invite Code: ABC234$suffix",
                "Code: ABC234$suffix"
            )) {
                assertTrue(
                    input,
                    GroupLogic
                        .extractInviteCodeInput(input) !=
                        "ABC234"
                )
            }
            assertNull(
                InviteLink.extractCodeFromUri(
                    "$host/join/ABC234$suffix"
                )
            )
            assertNull(
                InviteLink.extractCodeFromUri(
                    "$host/join?code=ABC234$suffix"
                )
            )
        }
        // Context-split: & on a path and
        // ? in a query value reject.
        assertTrue(
            GroupLogic.extractInviteCodeInput(
                "$host/join/ABC234&extra"
            ) != "ABC234"
        )
        assertTrue(
            GroupLogic.extractInviteCodeInput(
                "$host/join?code=ABC234?extra"
            ) != "ABC234"
        )
    }

    @Test
    fun f6_joinBox_legitLabelsExtract() {
        for (input in listOf(
            "Code: ABC234",
            "Kod: ABC234",
            "Group code: ABC234",
            "Invite link: ABC234",
            "Join: ABC234",
            "Join code: ABC234",
            "Group link: ABC234",
            "Code ABC234",
            "code: abc234",
            "Halqa\nCode: ABC234"
        )) {
            assertEquals(
                "ABC234",
                GroupLogic.extractInviteCodeInput(input)
            )
        }
        // Guards: hyphen-split, glued word
        // and a tight ?code= param are no
        // label; a space-only titlecase
        // word is no code.
        for (input in listOf(
            "Code: ABC-234",
            "decode: ABC234",
            "?code=ABC234",
            "Code Circle",
            "Join Durood Group"
        )) {
            assertTrue(
                input,
                GroupLogic
                    .extractInviteCodeInput(input) !=
                    "ABC234"
            )
        }
        // A fake label in a group name
        // still loses to the genuine
        // link / label below it.
        assertEquals(
            "ABC234",
            GroupLogic.extractInviteCodeInput(
                "Code: FAKE12\n" +
                    "Join: https://gen-lang-client-" +
                    "0318050933.firebaseapp.com" +
                    "/join/ABC234\n" +
                    "Invite Code: ABC234"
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
