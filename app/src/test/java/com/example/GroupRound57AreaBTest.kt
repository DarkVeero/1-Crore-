package com.example

import com.example.groups.CopyInviteLinkOutcome
import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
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
 * Round 57 Area B regression tests.
 * F1) Labels Guest/Visitor/VIP/
 *     Exclusive/Personal/Unique/
 *     One-time/Special/Official/New/
 *     Fresh/Latest/Updated/Changed/
 *     Welcome/Connect link, Invite/
 *     Access/Group voucher, Entry/
 *     Join ticket, Join now/here,
 *     Click here.
 * F2) Bridges Code as follows /
 *     follows / provided / given /
 *     mentioned / written / above,
 *     Kod diya hai / bhej raha hu /
 *     bhej diya / ye raha hai / hazir
 *     hai / upar hai / neeche diya
 *     hai / note kar lo / likh lena /
 *     copy kar lo / daal do / enter
 *     kar do / check karo / dekh lo /
 *     parh lo, Code copy/paste karo,
 *     use/istemal karna, کوڈ کاپی کرو /
 *     دیکھ لو / بھیج دیا / یہ رہا ہے.
 * F3) Routes invite/invites/join-us/
 *     joinnow/join_now/sign-up/
 *     sign_up/login/log-in/
 *     onboarding/redeem/claim/
 *     activate/verify/confirm/enrol/
 *     enroll/admission/referral/
 *     refer/member(s)/groups/rooms/
 *     chats/channels/communities/
 *     gates/entries/joins/joinings/
 *     invitations/registers/signups/
 *     welcomes/connects/shares/refs/
 *     memberships + pass/secret/
 *     private/hidden/direct/magic/
 *     deep/security/activation/
 *     registration/enrolment/voucher/
 *     ticket/promo/dawat/halqa, host
 *     and bare; params pass/password/
 *     secret/credential(s)/voucher/
 *     ticket/member/user/channel/
 *     room/chat/gate/entry/
 *     activation/auth/session/sid/t/
 *     k/v/g/i/r/joining/membership/
 *     register/signup/welcome/
 *     connect/share/community/magic/
 *     private/hidden/direct/deep/
 *     security/registration/
 *     enrolment/invite (bare
 *     join?invite=fake12 lower too);
 *     subdomains chat/room/gate/entry/
 *     register/signup/welcome/
 *     connect/share/ref/g/i/r/
 *     community/channel/magic/
 *     private/hidden/direct/deep/
 *     security/activation/
 *     registration/enrolment/member/
 *     referral/redeem/claim/verify/
 *     onboarding/login/admission/
 *     voucher/ticket/pass/secret.
 * F4) Disguise squared / negative /
 *     regional / modifier / ℂ label;
 *     squared / regional /
 *     superscript / subscript /
 *     circled-12 / modifier token.
 * F5) Multilingual دعوتی لنک, grup
 *     bağlantısı (folded-spelling
 *     regression: davet bağlantısı /
 *     grup şifresi / giriş / üyelik
 *     kodu too), Tamil குழு இணைப்பு /
 *     அழைப்பு குறியீடு, código de
 *     invitación, code d'invitation,
 *     Einladungscode / Gruppencode,
 *     código de convite, код
 *     приглашения / группы, 邀请码 /
 *     群码, 招待コード, 초대 코드.
 * F6) Join-box boundary . ; + _ ~ :
 *     parity with the landing page —
 *     ABC234.json / ;extra / +extra
 *     and twins reject on path /
 *     query / scheme / label.
 * F7) Top 3 lifetime negative
 *     coerces to 0, as rankedMembers
 *     already judged it.
 * Khas) Copy = POORA link, proven-
 *     published exact code only, chip
 *     "Invite link · CODE", clipboard-
 *     moment recheck, zero code-only.
 *     Landing/share owner-decision
 *     forms untouched. Rules arms
 *     (invite publisher delete,
 *     member_history days judged,
 *     group get owner-decision) are
 *     in firestore.test.js.
 * Written, not run (per task instruction).
 */
class GroupRound57AreaBTest {

    private fun group(name: String) = GroupItem(
        id = "grp_r57b",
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
            "Guest", "Visitor", "VIP",
            "Exclusive", "Personal",
            "Unique", "One-time", "Special",
            "Official", "New", "Fresh",
            "Latest", "Updated", "Changed",
            "Welcome", "Connect"
        )) {
            assertStrips("$prefix link")
        }
        for (label in listOf(
            "Invite voucher",
            "Access voucher",
            "Group voucher",
            "Entry ticket",
            "Join ticket",
            "Join now",
            "Join here",
            "Click here",
            "Join now link",
            "Click here link",
            "One time link",
            "Onetime link"
        )) {
            assertStrips(label)
        }
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Halqa Guest link: FAKE12"
            )
        )
        for (name in listOf(
            "?guest-link=FAKE12",
            "VIP linkage: FAKE12",
            "Personal code Circle",
            "Official ticket fake12",
            "Join nowhere: FAKE12",
            "Click hereabouts: FAKE12",
            "New Code Circle",
            "Changed link Circle"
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
            "Code as follows",
            "Code is as follows",
            "Code follows",
            "Code provided",
            "Code given",
            "Code mentioned",
            "Code written",
            "Code above",
            "Code is provided",
            "Code is given",
            "Code is mentioned",
            "Code is written",
            "Code is above",
            "Kod diya hai",
            "Kod bhej raha hu",
            "Kod bhej diya",
            "Kod ye raha hai",
            "Kod hazir hai",
            "Kod upar hai",
            "Kod neeche diya hai",
            "Kod note kar lo",
            "Kod likh lena",
            "Kod copy kar lo",
            "Kod daal do",
            "Kod enter kar do",
            "Kod check karo",
            "Kod dekh lo",
            "Kod parh lo",
            "Code copy karo",
            "Code paste karo",
            "Code use karna",
            "Code istemal karna",
            // کوڈ کاپی کرو / دیکھ لو /
            // بھیج دیا / یہ رہا ہے
            "کوڈ کاپی کرو",
            "کوڈ دیکھ لو",
            "کوڈ بھیج دیا",
            "کوڈ یہ رہا ہے",
            // Earlier bridges still strip.
            "Code given below",
            "Kod ye hai"
        )) {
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

    @Test
    fun f3_shareName_urlRoutesStripped() {
        for (route in listOf(
            "invite", "invites", "join-us",
            "joinnow", "join_now", "sign-up",
            "sign_up", "login", "log-in",
            "onboarding", "redeem", "claim",
            "activate", "verify", "confirm",
            "enrol", "enroll", "admission",
            "referral", "refer", "member",
            "members", "groups", "rooms",
            "chats", "channels",
            "communities", "gates",
            "entries", "joins", "joinings",
            "invitations", "registers",
            "signups", "welcomes",
            "connects", "shares", "refs",
            "memberships", "pass", "secret",
            "private", "hidden", "direct",
            "magic", "deep", "security",
            "activation", "registration",
            "enrolment", "voucher",
            "ticket", "promo", "dawat",
            "halqa",
            // Earlier routes still strip.
            "invitation", "joining", "join"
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
        assertEquals(
            "1 Crore Group",
            GroupLogic.sanitizeShareGroupName(
                "evil.com/join-us?code=FAKE-12"
            )
        )
        for (name in listOf(
            "evil.com/about/FAKE12",
            "about/FAKE12",
            "evil.com/invitesx/FAKE12",
            "halqas/FAKE12",
            "evil.com/halqa/about"
        )) {
            assertEquals(
                name,
                GroupLogic.sanitizeShareGroupName(name)
            )
        }
    }

    @Test
    fun f3_shareName_urlParamsStripped() {
        for (param in listOf(
            "pass", "password", "secret",
            "credential", "credentials",
            "voucher", "ticket", "member",
            "user", "channel", "room",
            "chat", "gate", "entry",
            "activation", "auth", "session",
            "sid", "t", "k", "v", "g", "i",
            "r", "joining", "membership",
            "register", "signup", "welcome",
            "connect", "share", "community",
            "magic", "private", "hidden",
            "direct", "deep", "security",
            "registration", "enrolment",
            "invite"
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
        // The bare lowercase form that
        // rode whole before this round.
        assertEquals(
            "1 Crore Group",
            GroupLogic.sanitizeShareGroupName(
                "join?invite=fake12"
            )
        )
    }

    @Test
    fun f3_shareName_urlSubdomainsStripped() {
        for (sub in listOf(
            "chat", "room", "gate", "entry",
            "register", "signup", "welcome",
            "connect", "share", "ref", "g",
            "i", "r", "community",
            "channel", "magic", "private",
            "hidden", "direct", "deep",
            "security", "activation",
            "registration", "enrolment",
            "member", "referral", "redeem",
            "claim", "verify", "onboarding",
            "login", "admission", "voucher",
            "ticket", "pass", "secret"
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
        // Round 58: plural subdomains
        // (chats.evil.com) strip now;
        // about.evil.com still stays.
        for (name in listOf(
            "about.evil.com/FAKE12"
        )) {
            assertEquals(
                name,
                GroupLogic.sanitizeShareGroupName(name)
            )
        }
    }

    // ---- F4 disguise fold ----

    @Test
    fun f4_shareName_disguisedLabelsAndTokensStripped() {
        for (label in listOf(
            // Squared / negative squared /
            // regional / modifier / ℂ.
            "🄲🄾🄳🄴",
            "🅲🅾🅳🅴",
            "🇨🇴🇩🇪",
            "ᶜᵒᵈᵉ",
            "ℂode",
            "ℂODE",
            "🄺🄾🄳",
            "🇰🇴🇩",
            "ᵏᵒᵈ"
        )) {
            assertStrips(label)
        }
        for (token in listOf(
            // Squared / regional /
            // circled-12 / subscript
            // digits / keycap digits.
            "🄵🄰🄺🄴12",
            "🇫🇦🇰🇪12",
            "FAKE⑫",
            "ⒻⒶⓀⒺ⑫",
            "FAKE₁₂",
            "FAKE1️⃣2️⃣"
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
        }
        // Superscript / modifier /
        // subscript-letter tokens fold
        // lowercase: colon strips, the
        // space-only guard stays.
        for (token in listOf(
            "ᶠᵃᵏᵉ¹²",
            "FₐKₑ₁₂"
        )) {
            assertEquals(
                "1 Crore Group",
                GroupLogic.sanitizeShareGroupName(
                    "Code: $token"
                )
            )
            assertEquals(
                "Code $token",
                GroupLogic.sanitizeShareGroupName(
                    "Code $token"
                )
            )
        }
        // The circled-number glyph cuts
        // whole: no half of ⑫ stands.
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Code: FAKE⑫ Halqa"
            )
        )
        for (name in listOf(
            "🄲🄾🄳🄴 circle",
            "🄲🄾🄳🄴 fake12",
            "ᶜᵒᵈᵉ fake12",
            "Code: FAKE⑫3"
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
            "دعوتی لنک",
            "grup bağlantısı",
            // Folded-spelling regression:
            // these rode whole while the
            // table held ğ/ş/ü literals the
            // fold had already stripped.
            "davet bağlantısı",
            "grup şifresi",
            "giriş kodu",
            "üyelik kodu",
            "davet baglantisi",
            "குழு இணைப்பு",
            "அழைப்பு குறியீடு",
            "código de invitación",
            "code d'invitation",
            "Einladungscode",
            "Gruppencode",
            "código de convite",
            "код приглашения",
            "код группы",
            "КОД ПРИГЛАШЕНИЯ",
            "Код Группы",
            "邀请码",
            "群码",
            "招待コード",
            "초대 코드",
            "초대코드"
        )) {
            assertStrips(label)
        }
        assertEquals(
            "邀请码圈: FAKE12",
            GroupLogic.sanitizeShareGroupName(
                "邀请码圈: FAKE12"
            )
        )
    }

    @Test
    fun f1f5_shareMessage_onlyRealInviteLines() {
        val message =
            GroupLogic.buildMergedWhatsAppInviteMessage(
                group(
                    name = "Guest link: FAKE12 " +
                        "evil.com/halqa/FAKE12"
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

    // ---- F6 join-box boundary ----

    @Test
    fun f6_joinBox_boundaryParityLanding() {
        val host =
            "https://gen-lang-client-0318050933" +
                ".firebaseapp.com"
        // Genuine forms still extract.
        for (input in listOf(
            "$host/join/ABC234",
            "$host/join?code=ABC234",
            "$host/join?code=ABC234&x=1",
            "onecrore://join/ABC234",
            "Invite Code: ABC234",
            "ABC234"
        )) {
            assertEquals(
                "ABC234",
                GroupLogic.extractInviteCodeInput(input)
            )
        }
        // . ; + _ ~ : suffixes reject,
        // exactly as the landing page /
        // InviteLink reject the value as
        // not exactly six chars.
        for (suffix in listOf(
            ".json", ";extra", "+extra",
            "_extra", "~extra", ":extra"
        )) {
            for (input in listOf(
                "$host/join/ABC234$suffix",
                "$host/join?code=ABC234$suffix",
                "onecrore://join/ABC234$suffix",
                "onecrore://join?code=ABC234$suffix",
                "Invite Code: ABC234$suffix"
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
    }

    // ---- F7 Top 3 negative lifetime ----

    @Test
    fun f7_topThree_negativeLifetimeCoerces() {
        val weekKey = GroupLogic.currentIsoWeekKey()
        fun member(
            userId: String,
            name: String,
            lifetime: Long
        ) = GroupMemberProgress(
            userId = userId,
            displayName = name,
            todayCount = 0L,
            todayDateKey = "",
            lifetimeTotalCount = lifetime,
            weeklyCount = 100L,
            weeklyDateKey = weekKey
        )
        val ranked = group("Halqa").copy(
            members = listOf(
                member("u_a", "Amina", -5L),
                member("u_b", "Bilal", 0L),
                member("u_c", "Tariq", -100L),
                member("u_d", "Zaid", 50L)
            )
        )
        // Weekly tie: Zaid (50), then the
        // coerced-zero three by name —
        // never Bilal ahead of Amina on a
        // corrupt negative.
        assertEquals(
            listOf("u_d", "u_a", "u_b"),
            ranked.weeklyTopThree().map { it.userId }
        )
        assertEquals(
            listOf("u_d", "u_a", "u_b", "u_c"),
            ranked.rankedMembers().map { it.userId }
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
