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
 * Round 60 Area B regression tests.
 * F1) Bare Member(s) / Admin / Owner /
 *     VIP / Guest / Premium / Free /
 *     Official / Private / Hidden /
 *     Direct / Instant / Quick / Fast /
 *     Easy / Simple / Public / Main /
 *     Primary / Final / Real / Actual /
 *     Valid / Active / Live / Current /
 *     Working / Ready / Pro / Plus /
 *     Extra / Another / Second / Other /
 *     Alternate / Backup / Reserve /
 *     Emergency / Temporary / Temp /
 *     Permanent / Lifetime / Limited /
 *     Unlimited / Restricted / Protected /
 *     Locked / Secure / Safe / Trusted /
 *     Verified / Approved / Authorized /
 *     Invitation / Invitee / Promo /
 *     Login / Signup / Register /
 *     Subscribe / Follow / Account /
 *     Profile / Dashboard / Home with a
 *     code token; guards Member Circle,
 *     space-only lowercase, ?member=.
 *     Community bare Halqa / Team /
 *     Family / Friends / Circle /
 *     Majlis / Jamaat / Mehfil / Sangat /
 *     Durood / Zikr / Salam and Tester
 *     stay owner-decision separate.
 * F2) Routes admin / owner / auth /
 *     account / profile / dashboard /
 *     main / public and glued mylink /
 *     getstarted / startnow / joinfree /
 *     joinhere / clickhere / taphere /
 *     openhere / enterhere / comehere /
 *     gohere / addnow / joinfast /
 *     quickjoin / easyjoin / fastjoin /
 *     instantjoin / directjoin /
 *     securejoin / privatejoin /
 *     publicjoin / officialjoin /
 *     premiumjoin / freejoin / groupjoin /
 *     teamjoin / familyjoin / circlejoin /
 *     halqajoin / mehfiljoin /
 *     sangatjoin / duroodjoin / zikrjoin /
 *     salamjoin / majlisjoin /
 *     jamaatjoin / friendsjoin /
 *     welcomehere / welcomenow /
 *     connectnow / sharenow / followme /
 *     joinwithus / joinwithme / bewithus /
 *     comealong / comejoin / letsjoin /
 *     letjoin / getinside / stepin /
 *     walkin / dropin / popin / checkin /
 *     registernow / subscribenow /
 *     followus / joinourgroup / joingroup /
 *     joingroupnow / invitegroup host+bare;
 *     about / home guards stay.
 * F3) Params admin / owner / account and
 *     every *-token (auth / access /
 *     session / login / invite / group /
 *     join / magic-token) host+bare;
 *     about / FAKE123 / auth-tokenx guards.
 * F4) Subdomains auth / account /
 *     profile / address / handle / come /
 *     credential / session / my / the /
 *     quick / fast / easy / simple /
 *     safe / trusted / approved /
 *     authorized / limited / unlimited /
 *     protected / locked / backup /
 *     emergency / temporary / lifetime /
 *     final / real / actual / current /
 *     extra / plus / pro / alternate /
 *     reserve / restricted.
 * F5) Bridges lo ji, pakro, utha lo,
 *     laga do, yaad rakho, rakh lena,
 *     le lena, yahan / idhar hai,
 *     shamil ho, chalo ji, bhej / de
 *     diya hai, mil gayi hai, ban / aa
 *     gaya, daal lo, enter / type / use /
 *     check / dekh / parh kar, yaad rakh,
 *     le, bhej de, mil; heads Code / Kod /
 *     Link / Invite / Join / Group;
 *     hazir ho gaya with token alone.
 * F6) Multilingual Enlace de grupo,
 *     Link do grupo, Lien du groupe,
 *     समूह लिंक, 群组链接, グループ招待リンク,
 *     لینک گروه, کد گروه, Odkaz pozvánky.
 * F7) Fold Georgian ბდეზთმპუფქ,
 *     Armenian աոռփք, Coptic ⲡⲍ,
 *     Greek ϳ, Cyrillic ҏԝԛ.
 * F8) Join-box F1 + Secret / Pass / OTP /
 *     PIN / QR / Scan / Access / Entry /
 *     Membership / Joining / Referral /
 *     Registration / Activation /
 *     Security / Portal / Door /
 *     Shortcut / Redirect / Address /
 *     Handle / App / Download / Open /
 *     Tap / Click / Press / Enter /
 *     Start / Go / Come / Room / Chat /
 *     Channel / Community / Gate /
 *     Session / Auth / Credential /
 *     Voucher / Ticket / Coupon / Number /
 *     ID / Welcome / Share / Connect /
 *     Group / Join us / Add me / Let me
 *     in extract; guards ?member=, blink:,
 *     space-only lowercase, ABC-234.
 * Khas) Copy = POORA link, proven-
 *     published exact code only, chip
 *     "Invite link · CODE", clipboard-
 *     moment recheck, zero code-only.
 *     Landing/share owner-decision
 *     forms untouched.
 * Written, not run (per task instruction).
 */
class GroupRound60AreaBTest {

    private fun group(name: String) = GroupItem(
        id = "grp_r60b",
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

    private val bareLabels = listOf(
        "Member", "Members", "Admin",
        "Owner", "VIP", "Guest", "Premium",
        "Free", "Official", "Private",
        "Hidden", "Direct", "Instant",
        "Quick", "Fast", "Easy", "Simple",
        "Public", "Main", "Primary",
        "Final", "Real", "Actual", "Valid",
        "Active", "Live", "Current",
        "Working", "Ready", "Pro", "Plus",
        "Extra", "Another", "Second",
        "Other", "Alternate", "Backup",
        "Reserve", "Emergency", "Temporary",
        "Temp", "Permanent", "Lifetime",
        "Limited", "Unlimited",
        "Restricted", "Protected", "Locked",
        "Secure", "Safe", "Trusted",
        "Verified", "Approved",
        "Authorized", "Invitation",
        "Invitee", "Promo", "Login",
        "Signup", "Register", "Subscribe",
        "Follow", "Account", "Profile",
        "Dashboard", "Home"
    )

    // ---- F1 bare labels ----

    @Test
    fun f1_shareName_bareLabelsStripped() {
        for (label in bareLabels) {
            assertStrips(label)
        }
        for (name in listOf(
            "?member=FAKE12",
            "Member Circle",
            "member fake12",
            "Durood Circle"
        )) {
            assertEquals(
                name,
                GroupLogic.sanitizeShareGroupName(name)
            )
        }
        // Community bare words and Tester
        // stay owner-decision separate.
        for (label in listOf(
            "Halqa", "Team", "Family",
            "Friends", "Circle", "Majlis",
            "Jamaat", "Mehfil", "Sangat",
            "Durood", "Zikr", "Salam",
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

    // ---- F2 routes ----

    @Test
    fun f2_shareName_urlRoutesStripped() {
        val routes = listOf(
            "admin", "owner", "auth",
            "account", "profile",
            "dashboard", "main", "public",
            "mylink", "getstarted",
            "startnow", "joinfree",
            "joinhere", "clickhere",
            "taphere", "openhere",
            "enterhere", "comehere",
            "gohere", "addnow", "joinfast",
            "quickjoin", "easyjoin",
            "fastjoin", "instantjoin",
            "directjoin", "securejoin",
            "privatejoin", "publicjoin",
            "officialjoin", "premiumjoin",
            "freejoin", "groupjoin",
            "teamjoin", "familyjoin",
            "circlejoin", "halqajoin",
            "mehfiljoin", "sangatjoin",
            "duroodjoin", "zikrjoin",
            "salamjoin", "majlisjoin",
            "jamaatjoin", "friendsjoin",
            "welcomehere", "welcomenow",
            "connectnow", "sharenow",
            "followme", "joinwithus",
            "joinwithme", "bewithus",
            "comealong", "comejoin",
            "letsjoin", "letjoin",
            "getinside", "stepin", "walkin",
            "dropin", "popin", "checkin",
            "registernow", "subscribenow",
            "followus", "joinourgroup",
            "joingroup", "joingroupnow",
            "invitegroup"
        )
        for (route in routes) {
            for (fake in listOf(
                "evil.com/$route/FAKE12",
                "evil.com/$route/fake12",
                "$route/FAKE12"
            )) {
                assertEquals(
                    "1 Crore Group",
                    GroupLogic
                        .sanitizeShareGroupName(fake)
                )
            }
            for (name in listOf(
                "evil.com/$route/about",
                "evil.com/$route/FAKE123",
                "$route/FAKE123",
                "$route/fake12"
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

    // ---- F3 params ----

    @Test
    fun f3_shareName_urlParamsStripped() {
        val params = listOf(
            "admin", "owner", "account",
            "auth-token", "access-token",
            "session-token", "login-token",
            "invite-token", "group-token",
            "join-token", "magic-token",
            "x-token", "auth_token"
        )
        for (param in params) {
            for (fake in listOf(
                "evil.com/join?$param=FAKE12",
                "join?$param=fake12"
            )) {
                assertEquals(
                    "1 Crore Group",
                    GroupLogic
                        .sanitizeShareGroupName(fake)
                )
            }
            for (name in listOf(
                "join?$param=about",
                "join?$param=FAKE123",
                "join?${param}x=FAKE12"
            )) {
                assertEquals(
                    name,
                    GroupLogic
                        .sanitizeShareGroupName(name)
                )
            }
        }
        for (name in listOf(
            "join?xtoken=FAKE12",
            "join?auth-tokenx=FAKE12",
            "join?about=FAKE12"
        )) {
            assertEquals(
                name,
                GroupLogic.sanitizeShareGroupName(name)
            )
        }
    }

    // ---- F4 subdomains ----

    @Test
    fun f4_shareName_urlSubdomainsStripped() {
        val subs = listOf(
            "auth", "account", "profile",
            "address", "handle", "come",
            "credential", "session", "my",
            "the", "quick", "fast", "easy",
            "simple", "safe", "trusted",
            "approved", "authorized",
            "limited", "unlimited",
            "protected", "locked", "backup",
            "emergency", "temporary",
            "lifetime", "final", "real",
            "actual", "current", "extra",
            "plus", "pro", "alternate",
            "reserve", "restricted"
        )
        for (sub in subs) {
            for (fake in listOf(
                "$sub.evil.com/FAKE12",
                "$sub.evil.com/fake12",
                "https://$sub.evil.com/FAKE12"
            )) {
                assertEquals(
                    "1 Crore Group",
                    GroupLogic
                        .sanitizeShareGroupName(fake)
                )
            }
            for (name in listOf(
                "$sub.evil.com/about",
                "$sub.evil.com/FAKE123"
            )) {
                assertEquals(
                    name,
                    GroupLogic
                        .sanitizeShareGroupName(name)
                )
            }
        }
    }

    // ---- F5 bridges ----

    @Test
    fun f5_shareName_bridgesStripped() {
        val bridges = listOf(
            "lo ji", "pakro", "utha lo",
            "laga do", "yaad rakho",
            "rakh lena", "le lena",
            "yahan hai", "idhar hai",
            "shamil ho", "chalo ji",
            "bhej diya hai", "de diya hai",
            "mil gayi hai", "ban gaya",
            "aa gaya", "daal lo",
            "enter kar", "type kar",
            "use kar", "check kar",
            "dekh kar", "parh kar",
            "yaad rakh", "le", "bhej de",
            "mil", "hazir ho gaya"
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
                assertEquals(
                    "$head $bridge Halqa",
                    GroupLogic
                        .sanitizeShareGroupName(
                            "$head $bridge Halqa"
                        )
                )
            }
        }
        // Hazir ho gaya with the token alone.
        assertStrips("Hazir ho gaya")
    }

    // ---- F6 multilingual labels ----

    @Test
    fun f6_shareName_multilingualLabelsStripped() {
        for (label in listOf(
            "Enlace de grupo",
            "Link do grupo",
            "Lien du groupe",
            "समूह लिंक",
            "群组链接",
            "グループ招待リンク",
            "لینک گروه",
            "کد گروه",
            "Odkaz pozvánky"
        )) {
            assertStrips(label)
        }
    }

    @Test
    fun f1f6_shareMessage_onlyRealInviteLines() {
        val message =
            GroupLogic.buildMergedWhatsAppInviteMessage(
                group(
                    name = "Member: FAKE12 " +
                        "evil.com/admin/FAKE12"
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

    // ---- F7 disguise fold ----

    @Test
    fun f7_shareName_disguisedLabelsStripped() {
        for (label in listOf(
            // Georgian ბდეზთმპუფქ.
            "memბer link", "coდe",
            "sეcret", "priზe link",
            "tickeთ", "მagic link",
            "პortal", "groუp link",
            "ფree link", "linქ",
            // Armenian աոռփք.
            "աccess", "cոde",
            "gռoup link", "փortal", "քr",
            // Coptic ⲡⲍ.
            "ⲡortal", "priⲍe link",
            // Greek ϳ.
            "ϳoin link",
            // Cyrillic ҏԝԛ.
            "gҏoup link", "ԝelcome", "ԛr"
        )) {
            assertStrips(label)
        }
        assertEquals(
            "1 Crore Group",
            GroupLogic.sanitizeShareGroupName(
                "Code FზKE12"
            )
        )
        assertEquals(
            "Code: FზKE123",
            GroupLogic.sanitizeShareGroupName(
                "Code: FზKE123"
            )
        )
    }

    // ---- F8 join-box labels ----

    @Test
    fun f8_joinBox_legitLabelsExtract() {
        val labels = bareLabels + listOf(
            "Secret", "Pass", "OTP", "PIN",
            "QR", "Scan", "Access", "Entry",
            "Membership", "Joining",
            "Referral", "Registration",
            "Activation", "Security",
            "Portal", "Door", "Shortcut",
            "Redirect", "Address", "Handle",
            "App", "Download", "Open", "Tap",
            "Click", "Press", "Enter",
            "Start", "Go", "Come", "Room",
            "Chat", "Channel", "Community",
            "Gate", "Session", "Auth",
            "Credential", "Voucher",
            "Ticket", "Coupon", "Number",
            "ID", "Welcome", "Share",
            "Connect", "Group", "Join us",
            "Add me", "Let me in",
            "Link", "Token", "URL", "Key"
        )
        for (label in labels) {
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
                "$label: ABC-234"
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
        for (input in listOf(
            "?member=ABC234",
            "blink: ABC234",
            "?auth-token=ABC234",
            "?invite-link=ABC234"
        )) {
            assertTrue(
                input,
                GroupLogic
                    .extractInviteCodeInput(input) !=
                    "ABC234"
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
