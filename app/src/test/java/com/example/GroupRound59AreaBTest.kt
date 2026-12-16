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
 * Round 59 Area B regression tests.
 * F1) Bare nouns Link / Links / URL /
 *     Token / Key / Secret / Pass /
 *     Voucher / Ticket / Coupon /
 *     Number / ID / Entry / Access /
 *     Membership / Joining / Group /
 *     Scan / QR / Credential / Auth /
 *     Session / Gate / Room / Chat /
 *     Channel / Community / Welcome /
 *     Connect / Share / Referral /
 *     Registration / Activation /
 *     Security / Magic / Portal / Door /
 *     Shortcut / Redirect / Address /
 *     Handle / App / Download / Open /
 *     Tap / Click / Press / Enter /
 *     Start / Go / Come and phrases
 *     Add me / Let me in / Join us with
 *     a code token; prefixes Golden /
 *     Super / Mega / Ultra / Best / Top /
 *     First / Royal / Diamond / Elite /
 *     Prime / Grand / Shared / Common /
 *     General / Regular / Standard /
 *     Basic / Short / Shortcut / Rapid /
 *     Swift / Express / Urgent /
 *     Original / Genuine / Ultimate /
 *     Bonus / Gift / Reward / Prize /
 *     Offer / Deal / Promo link.
 * F2) Bridges Code/Kod this is, note
 *     karna/lena, likh kar lo, copy kar
 *     lena, paste kar lo, save/share/
 *     send/forward karna, bhej do/dena/
 *     raha, de raha hu, de diya, mil
 *     gayi/gya, lagana, lagaa lo, daal
 *     dena, enter/type/use/istemal/
 *     check kar lo, dekh/parh/padh lena,
 *     yaad kar lo/rakhna, rakh lo, le
 *     lo, hazir, upar/neeche diya/likha
 *     hai, here is, this one (is), for
 *     all/everybody, sab/aap ke liye,
 *     tayyar (hai), ban/aa gaya hai,
 *     share/send/forward/copy/save/
 *     note/likh/daal/laga/enter/use/
 *     check kar diya, dekh/parh liya,
 *     de do/dena, bata raha hu/diya,
 *     sun lo/suno/dekho, is ko/isko
 *     lagao/daalo/enter/use karo,
 *     click/tap/press kar do, open kar
 *     lo/karo, kholo/khol lo, join kar
 *     lo/karo/karna, shamil ho jao,
 *     aa jao/ajao, chalo.
 * F3) Routes link/links/url/urls/token/
 *     key/id/go/in/portal/door/shortcut/
 *     short/redirect/forward/goto/add/
 *     addme/add-me/letmein/come/come-in/
 *     getin/get-in/inside/enter-now/
 *     signupnow/register-now/become/
 *     member-now/golden/super/best/top/
 *     first/prime/elite/royal/shared/
 *     common/general/regular/standard/
 *     basic/gift/reward/bonus/prize/
 *     offer/deal/promotion/discount/
 *     free/click/press/begin/launch/
 *     follow/follow-me/get/getlink/
 *     get-link/getcode/shortlink/
 *     short-link/mehfil/sangat/family/
 *     friends host+bare; params link/
 *     url/go/in/portal/shortcut/
 *     redirect/add-me/get-in/golden/
 *     best/free/click/follow/get/mehfil/
 *     sangat/family/friends and every
 *     *-link; subdomains link/url/go/in/
 *     portal/shortcut/forward/goto/add/
 *     add-me/come-in/get-in/inside/
 *     joinnow/golden/best/top/first/
 *     prime/elite/royal/shared/common/
 *     general/standard/basic/prize/deal/
 *     free/click/press/begin/launch/
 *     follow/get/get-link/mehfil/sangat/
 *     family/friends and every *-link.
 *     Guards about/home/page/site/help/
 *     info stay.
 * F4) Disguise fold Coptic
 *     ⲓⲛⲗⲅⲇⲏⲙⲃⲩ, Armenian
 *     իլնկգտրսվխցզբմպհջֆյւ, Cherokee
 *     ᎬᎥᏁᏉᏖᎧᏫᏍᏝᏦᎫᏀᏒᏬᏢ, Georgian
 *     ოიალნკგტრსვხცძწჭჟღყშჩჯჰ,
 *     Canadian ᐃ-ᐧ range, ambiguous
 *     readings judged in variant views.
 * F5) Multilingual Italian Codice/Link
 *     di invito/del gruppo, Dutch
 *     Uitnodigingslink/code, Groepslink/
 *     code, Polish Kod zaproszenia/grupy,
 *     Link do grupy, Czech Kód pozvánky/
 *     skupiny, Odkaz na skupinu,
 *     Hungarian Meghívó/Csoport link/kód,
 *     Indonesian Link undangan/grup,
 *     Vietnamese Link/Mã mời/nhóm,
 *     Ukrainian Код/Посилання
 *     запрошення/групи, Thai ลิงก์กลุ่ม,
 *     Japanese グループリンク, Korean
 *     그룹 링크, Bengali গ্রুপ লিংক/কোড,
 *     Punjabi ਗਰੁੱਪ ਲਿੰਕ, Gujarati
 *     ગ્રુપ લિંક, Telugu/Kannada/
 *     Malayalam invite+group, Sinhala
 *     ආරාධනා/කණ්ඩායම් සබැඳිය/කේතය.
 * F6) Join-box Link:/Token:/URL:/Key:
 *     extraction; unicode/fullwidth
 *     punctuation boundary, segment
 *     reject on path+label, context-split
 *     legit suffix stay.
 * F7) Rules: none this round.
 * Khas) Copy = POORA link, proven-
 *     published exact code only, chip
 *     "Invite link · CODE", clipboard-
 *     moment recheck, zero code-only.
 *     Landing/share owner-decision
 *     forms untouched.
 * Written, not run (per task instruction).
 */
class GroupRound59AreaBTest {

    private fun group(name: String) = GroupItem(
        id = "grp_r59b",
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

    // ---- F1 bare nouns / prefixes ----

    @Test
    fun f1_shareName_bareNounsStripped() {
        for (label in listOf(
            "Link", "Links", "URL", "Token",
            "Key", "Secret", "Pass",
            "Voucher", "Ticket", "Coupon",
            "Number", "ID", "Entry",
            "Access", "Membership",
            "Joining", "Group", "Scan", "QR",
            "Credential", "Auth", "Session",
            "Gate", "Room", "Chat",
            "Channel", "Community",
            "Welcome", "Connect", "Share",
            "Referral", "Registration",
            "Activation", "Security",
            "Magic", "Portal", "Door",
            "Shortcut", "Redirect",
            "Address", "Handle", "App",
            "Download", "Open", "Tap",
            "Click", "Press", "Enter",
            "Start", "Go", "Come",
            "Add me", "Let me in", "Join us"
        )) {
            assertStrips(label)
        }
        for (prefix in listOf(
            "Golden", "Super", "Mega",
            "Ultra", "Best", "Top", "First",
            "Royal", "Diamond", "Elite",
            "Prime", "Grand", "Shared",
            "Common", "General", "Regular",
            "Standard", "Basic", "Short",
            "Shortcut", "Rapid", "Swift",
            "Express", "Urgent", "Original",
            "Genuine", "Ultimate", "Bonus",
            "Gift", "Reward", "Prize",
            "Offer", "Deal", "Promo"
        )) {
            assertStrips("$prefix link")
        }
        for (name in listOf(
            "?link=FAKE12",
            "?invite-link=FAKE12",
            "?guest-link=FAKE12",
            "?magic-link=FAKE12",
            "Linkage: FAKE12",
            "Grouping: FAKE12",
            "Golden linkage: FAKE12",
            "join/fake12",
            "group/fake12",
            "enter/fake12",
            "joining/fake12",
            "link/fake12",
            "Durood Circle",
            "Halqa Code: FAKE12"
        )) {
            assertEquals(
                if (name.startsWith("Halqa")) {
                    "Halqa"
                } else {
                    name
                },
                GroupLogic.sanitizeShareGroupName(name)
            )
        }
    }

    // ---- F2 bridges ----

    @Test
    fun f2_shareName_bridgesStripped() {
        val bridges = listOf(
            "this is", "note karna",
            "note lena", "likh kar lo",
            "copy kar lena", "paste kar lo",
            "save karna", "share karna",
            "send karna", "forward karna",
            "bhej do", "bhej dena",
            "bhej raha", "de raha hu",
            "de diya", "mil gayi", "mil gya",
            "lagana", "lagaa lo",
            "daal dena", "enter kar lo",
            "type kar lo", "use kar lo",
            "istemal kar lo", "check kar lo",
            "dekh lena", "parh lena",
            "padh lena", "yaad kar lo",
            "yaad rakhna", "rakh lo", "le lo",
            "hazir", "upar diya hai",
            "upar likha hai",
            "neeche diya hai",
            "neeche likha hai", "here is",
            "this one", "this one is",
            "for all", "for everybody",
            "sab ke liye", "aap ke liye",
            "tayyar", "tayyar hai",
            "ban gaya hai", "aa gaya hai",
            "share kar diya", "send kar diya",
            "forward kar diya",
            "copy kar diya", "save kar diya",
            "note kar diya", "likh kar diya",
            "daal kar diya", "laga kar diya",
            "enter kar diya", "use kar diya",
            "check kar diya", "dekh liya",
            "parh liya", "de do", "de dena",
            "bata raha hu", "bata diya",
            "sun lo", "suno", "dekho",
            "is ko lagao", "isko lagao",
            "is ko daalo", "isko daalo",
            "is ko enter karo",
            "isko enter karo",
            "is ko use karo", "isko use karo",
            "click kar do", "tap kar do",
            "press kar do", "open kar lo",
            "open karo", "kholo", "khol lo",
            "join kar lo", "join karo",
            "join karna", "shamil ho jao",
            "aa jao", "ajao", "chalo"
        )
        for (head in listOf("Code", "Kod")) {
            for (bridge in bridges) {
                for (fake in listOf(
                    "$head $bridge: FAKE12",
                    "$head $bridge FAKE12",
                    "$head $bridge: fake12"
                )) {
                    assertEquals(
                        "1 Crore Group",
                        GroupLogic
                            .sanitizeShareGroupName(fake)
                    )
                }
                assertEquals(
                    "$head $bridge Halqa",
                    GroupLogic.sanitizeShareGroupName(
                        "$head $bridge Halqa"
                    )
                )
            }
        }
    }

    // ---- F3 routes / params / subdomains ----

    private val routes = listOf(
        "link", "links", "url", "urls",
        "token", "key", "id", "go", "in",
        "portal", "door", "shortcut",
        "short", "redirect", "forward",
        "goto", "add", "addme", "add-me",
        "letmein", "come", "come-in",
        "getin", "get-in", "inside",
        "enter-now", "signupnow",
        "register-now", "become",
        "member-now", "golden", "super",
        "best", "top", "first", "prime",
        "elite", "royal", "shared",
        "common", "general", "regular",
        "standard", "basic", "gift",
        "reward", "bonus", "prize",
        "offer", "deal", "promotion",
        "discount", "free", "click",
        "press", "begin", "launch",
        "follow", "follow-me", "get",
        "getlink", "get-link", "getcode",
        "shortlink", "short-link",
        "mehfil", "sangat", "family",
        "friends"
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
                    GroupLogic.sanitizeShareGroupName(name)
                )
            }
        }
    }

    @Test
    fun f3_shareName_urlParamsStripped() {
        val params = listOf(
            "link", "url", "go", "in",
            "portal", "shortcut", "redirect",
            "add-me", "get-in", "golden",
            "best", "free", "click",
            "follow", "get", "mehfil",
            "sangat", "family", "friends",
            "invite-link", "group-link",
            "join-link", "magic-link",
            "deep-link", "short-link",
            "direct-link", "my-link", "x-link"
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
        assertEquals(
            "join?xlink=FAKE12",
            GroupLogic.sanitizeShareGroupName(
                "join?xlink=FAKE12"
            )
        )
    }

    @Test
    fun f3_shareName_urlSubdomainsStripped() {
        val subs = listOf(
            "link", "url", "go", "in",
            "portal", "shortcut", "forward",
            "goto", "add", "add-me",
            "come-in", "get-in", "inside",
            "joinnow", "golden", "best",
            "top", "first", "prime", "elite",
            "royal", "shared", "common",
            "general", "standard", "basic",
            "prize", "deal", "free", "click",
            "press", "begin", "launch",
            "follow", "get", "get-link",
            "mehfil", "sangat", "family",
            "friends", "invite-link", "my-link"
        )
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
    }

    // ---- F4 disguise fold ----

    @Test
    fun f4_shareName_disguisedLabelsStripped() {
        for (label in listOf(
            // Coptic.
            "lⲓnk", "joiⲛ", "ⲗink",
            "ⲅroup link", "gⲅoup link",
            "coⲇe", "sⲏare link", "liⲏk",
            "codⲏ", "ⲙagic link",
            "memⲃer link", "ⲃoucher",
            "groⲩp link",
            // Armenian.
            "lինk", "լink", "liնk", "linկ",
            "գroup link", "tickeտ",
            "gրoup link", "սhare link",
            "վoucher", "eխclusive link",
            "aցcess", "priզe link",
            "memբer link", "մagic link",
            "պortal", "sհare link",
            "ջoin link", "ֆree link",
            "securitյ link", "doւnload",
            // Cherokee.
            "codᎬ", "lᎥnk", "inᎥite link",
            "liᏁk", "sᏁare link", "cᏉde",
            "tickeᏖ", "Ꭷod", "welcᏫme",
            "Ꮝhare link", "Ꮭink", "linᏦ",
            "Ꭻoin link", "Ꮐroup link",
            "gᏒoup link", "doᏬnload",
            "memᏢer link",
            // Georgian.
            "cოde", "lიnk", "mაgic link",
            "ლink", "joiნ", "linკ",
            "გroup link", "tickeტ",
            "gრoup link", "სhare link",
            "ვoucher", "eხclusive link",
            "aცcess", "priძe link",
            "aწcess", "aჭcess", "ჟoin link",
            "ღroup link", "ყr",
            "შhare link", "ჩhat", "ჯoin link",
            "sჰare link",
            // Canadian syllabics.
            "lᐃnk", "cᐅde", "mᐊgic link",
            "codᐈ", "ᐌelcome", "doᐎnload",
            "ᐗelcome"
        )) {
            assertStrips(label)
        }
        assertEquals(
            "1 Crore Group",
            GroupLogic.sanitizeShareGroupName(
                "Code FᐊKE12"
            )
        )
        assertEquals(
            "Code: FᐊKE123",
            GroupLogic.sanitizeShareGroupName(
                "Code: FᐊKE123"
            )
        )
    }

    // ---- F5 multilingual labels ----

    @Test
    fun f5_shareName_multilingualLabelsStripped() {
        for (label in listOf(
            "Codice di invito",
            "Codice del gruppo",
            "Link di invito",
            "Link del gruppo",
            "Uitnodigingslink",
            "Uitnodigingscode",
            "Groepslink", "Groepscode",
            "Kod zaproszenia", "Kod grupy",
            "Link do grupy",
            "Kód pozvánky", "Kód skupiny",
            "Odkaz na skupinu",
            "Meghívó link", "Meghívó kód",
            "Csoport link", "Csoport kód",
            "Link undangan", "Link grup",
            "Link mời", "Link nhóm",
            "Mã mời", "Mã nhóm",
            "Код запрошення", "Код групи",
            "Посилання запрошення",
            "Посилання групи",
            "код запрошення",
            "посилання групи",
            "КОД ЗАПРОШЕННЯ",
            "ПОСИЛАННЯ ГРУПИ",
            "ลิงก์กลุ่ม", "グループリンク",
            "그룹 링크", "গ্রুপ লিংক",
            "গ্রুপ কোড", "ਗਰੁੱਪ ਲਿੰਕ",
            "ગ્રુપ લિંક", "ఆహ్వాన లింక్",
            "గ్రూప్ లింక్", "ಆಹ್ವಾನ ಲಿಂಕ್",
            "ಗುಂಪು ಲಿಂಕ್", "ക്ഷണ ലിങ്ക്",
            "ഗ്രൂപ്പ് ലിങ്ക്",
            "ආරාධනා සබැඳිය",
            "ආරාධනා කේතය",
            "කණ්ඩායම් සබැඳිය",
            "කණ්ඩායම් කේතය"
        )) {
            assertStrips(label)
        }
    }

    @Test
    fun f1f5_shareMessage_onlyRealInviteLines() {
        val message =
            GroupLogic.buildMergedWhatsAppInviteMessage(
                group(
                    name = "Golden link: FAKE12 " +
                        "evil.com/link/FAKE12"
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

    // ---- F6 join-box labels + boundary ----

    @Test
    fun f6_joinBox_legitLabelsExtract() {
        for (input in listOf(
            "Link: ABC234",
            "Token: ABC234",
            "URL: ABC234",
            "Key: ABC234",
            "Link ABC234",
            "link: abc234",
            "Halqa\nLink: ABC234"
        )) {
            assertEquals(
                "ABC234",
                GroupLogic.extractInviteCodeInput(input)
            )
        }
        for (input in listOf(
            "?link=ABC234",
            "?token=ABC234",
            "blink: ABC234",
            "Link abc234",
            "Link: ABC-234"
        )) {
            assertTrue(
                input,
                GroupLogic
                    .extractInviteCodeInput(input) !=
                    "ABC234"
            )
        }
    }

    @Test
    fun f6_joinBox_unicodeBoundaryContextSplit() {
        val host =
            "https://gen-lang-client-0318050933" +
                ".firebaseapp.com"
        for (input in listOf(
            "$host/join/ABC234",
            "$host/join/ABC234#frag",
            "$host/join/ABC234?x=1",
            "$host/join/ABC234＃frag",
            "$host/join/ABC234？x=1",
            "$host/join?code=ABC234&x=1",
            "$host/join?code=ABC234#frag",
            "$host/join?code=ABC234＆x=1",
            "$host/join?code=ABC234＃frag",
            "【$host/join/ABC234】",
            "$host/join/ABC234！",
            "Code: ABC234！",
            "Code: ABC234， join karo"
        )) {
            assertEquals(
                "ABC234",
                GroupLogic.extractInviteCodeInput(input)
            )
        }
        val marks =
            "§¶†‡‰′″‹›※‼⁇⁉⁄«»¡¿„“”‘’‚‐‑‒―‖" +
                "【】〔〕〈〉《》「」『』" +
                "！＂＃＄％＆＇（）＊＋，－．／：；" +
                "＜＝＞？＠［＼］＾＿｀｛｜｝～"
        for (mark in marks) {
            for (input in listOf(
                "$host/join/ABC234${mark}extra",
                "$host/join?code=ABC234${mark}extra",
                "onecrore://join/ABC234${mark}extra",
                "Code: ABC234${mark}extra",
                "Link: ABC234${mark}extra"
            )) {
                // Legit suffix context:
                // ＃frag / ？query on a path,
                // ＆param / ＃frag on a query.
                if (mark in "＃？" &&
                    "/join/ABC234" in input
                ) {
                    continue
                }
                if (mark in "＆＃" &&
                    "?code=" in input
                ) {
                    continue
                }
                assertTrue(
                    input,
                    GroupLogic
                        .extractInviteCodeInput(input) !=
                        "ABC234"
                )
            }
        }
        assertTrue(
            GroupLogic.extractInviteCodeInput(
                "$host/join/ABC234！ｅｘｔｒａ"
            ) != "ABC234"
        )
        assertNull(
            InviteLink.extractCodeFromUri(
                "$host/join/ABC234§extra"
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
