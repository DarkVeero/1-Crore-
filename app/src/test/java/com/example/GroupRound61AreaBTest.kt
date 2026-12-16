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
 * Round 61 Area B regression tests.
 * F1) Bare Leader / Chief / Boss /
 *     Head / Captain / Moderator /
 *     Mod / Staff / Crew / Support /
 *     Helper / Volunteer / Subscriber
 *     / Follower / Viewer / Audience /
 *     Participant / Attendee / Player
 *     / User / Customer / Client /
 *     Partner / Sponsor / Donor /
 *     Patron / Benefactor /
 *     Contributor / Organizer /
 *     Coordinator / Manager /
 *     Supervisor / Director /
 *     President / Chairman /
 *     Secretary / Treasurer / Founder
 *     / Creator / Author / Editor /
 *     Publisher / Host / Speaker /
 *     Newcomer / Beginner / Starter /
 *     Regular / Loyal / Elite / Royal
 *     / Gold / Silver / Diamond /
 *     Platinum / Bronze / Star /
 *     Super / Mega / Ultra / Prime /
 *     Max / King / Prince / Hero /
 *     Legend / Champion / Winner /
 *     Top / Best / First / Closed /
 *     Sealed / Guarded / Shielded /
 *     Encrypted / Coded / Masked /
 *     Anonymous / Unknown / Unlisted
 *     / Invisible / Silent / Quiet /
 *     Inside / Inner / Internal /
 *     External / Individual / Solo /
 *     Single / Double / Triple / Full
 *     / Complete / Total / Whole /
 *     Entire / Ultimate / Supreme /
 *     Perfect / True / Genuine /
 *     Original / Authentic /
 *     Certified / Licensed /
 *     Registered / Enrolled / Listed
 *     / Known / Famous / Popular /
 *     Trending / Hot / Cool /
 *     Username / Signin / Badge /
 *     Card / Keycard / Stamp / Seal /
 *     Signature / Permission / Grant
 *     / Approval / Verification /
 *     Confirmation / Enrollment /
 *     Subscription / Leaders / Admins
 *     / Owners / Guests / Visitors
 *     share-strip and join-box
 *     extract; Passcode / Password /
 *     Passphrase extract. Guards
 *     Leader Circle, space-only
 *     lowercase, ?leader=. Community
 *     bare Halqa / Team / Family /
 *     Friends / Circle / Majlis /
 *     Jamaat / Mehfil / Sangat /
 *     Durood / Zikr / Salam and Tester
 *     stay owner-decision separate.
 * F2) Routes leader / chief / boss /
 *     mod / staff / crew / support /
 *     faq / contact / details / view /
 *     show / see / look / watch /
 *     read / listen / play / inner /
 *     gold / star / ready / index /
 *     landing / web / grab / accept /
 *     allow / permit / grant / unlock
 *     / close / lock / true / genuine
 *     / original / authentic /
 *     certified and glued joinin /
 *     joinup / loginnow / comein /
 *     comeinside / stepinside /
 *     walkinside / dropby / popby /
 *     clicknow / tapnow / pressnow /
 *     opennow / startjoin / beginjoin
 *     / letsgo / comeon / hurryup /
 *     actnow / applynow / enrollnow /
 *     registerme / addmein /
 *     countmein / includeme /
 *     signmeup / hookmeup / dontwait
 *     / lastchance host+bare; about /
 *     home guards stay.
 * F3) Params leader / chief / boss /
 *     mod / staff / crew / support /
 *     view / show / activate / accept
 *     / unlock / gold / elite / royal
 *     / star / top / first / index /
 *     landing / passcode / username /
 *     badge / card / stamp / seal /
 *     signature / permission / grant
 *     / approval / verification /
 *     confirmation / enrollment /
 *     subscription / participant /
 *     attendee / subscriber /
 *     follower / viewer / audience /
 *     player / customer / client /
 *     partner / sponsor / donor /
 *     patron / founder / creator /
 *     host / speaker / organizer /
 *     manager / director / president
 *     / chairman / secretary /
 *     treasurer / volunteer / helper
 *     / quick / fast / easy / simple
 *     / final / real / actual /
 *     current / pro / plus / extra /
 *     another / second / other /
 *     alternate / reserve / emergency
 *     / temporary / temp / permanent
 *     / lifetime / limited /
 *     unlimited / restricted /
 *     protected / locked / safe /
 *     trusted / approved / authorized
 *     / invitation / invitee /
 *     profile / dashboard host+bare.
 * F4) Param suffixes *-key / *-pass /
 *     *-id / *-url / *-route /
 *     *-path / *-page for auth /
 *     access / session / login /
 *     invite / group / join / magic /
 *     secret / private / public /
 *     member / admin / owner / guest
 *     / vip prefixes (hyphen and
 *     underscore), host+bare; guards
 *     auth-keyx / xkey / monkey.
 * F5) Subdomains chief / boss / mod /
 *     staff / crew / support / view /
 *     show / web / activate / accept
 *     / unlock / gold / index /
 *     internal / one / single /
 *     double / full / complete /
 *     total / ultimate / supreme /
 *     perfect / true / genuine /
 *     original / authentic /
 *     certified / registered /
 *     enrolled / listed / known /
 *     famous / hot / cool / www2 / m
 *     / mobile / wap / touch / lite /
 *     micro / beta / alpha / test /
 *     demo / trial / preview / dev /
 *     prod / cdn / static / assets /
 *     media / files / install /
 *     update / upgrade / v1 / v2.
 * F6) Bridges is se / par / mein,
 *     yahan / idhar se, samne hai,
 *     saath hai / do / aao, ho gaya,
 *     kar do / lena, ho / ban jao,
 *     aao, jaldi karo / aao, der /
 *     miss na karo, chorna / bhoolna
 *     mat, yaad / dhyaan se, parho,
 *     samjho, paste kar do, bharo,
 *     try karo, azmao, shuru karo,
 *     member ban jao, hissa bano,
 *     sab aao, hazir kar diya, le
 *     jao, utha kar, pakad / tham /
 *     sambhal lo, dekhna, sunna,
 *     parhna; heads Code / Kod /
 *     Link / Invite / Join / Group.
 * F7) Multilingual গ্রুপ লিঙ্ক, गट
 *     लिंक, समूह लिङ्क, အုပ်စုလင့်ခ်,
 *     តំណក្រុម, Σύνδεσμος ομάδας,
 *     קישור קבוצה, የቡድን አገናኝ,
 *     ჯგუფის ბმული, խմբի հղում, qrup
 *     linki, топ сілтемесі, guruh
 *     havolasi, link de grup, cod de
 *     invitație, Código de grupo,
 *     Link undangan grup, Link ng
 *     grupo, Mã nhóm, ลิงก์คำเชิญ,
 *     รหัสคำเชิญ, 그룹 초대,
 *     グループ招待, 群邀请, 邀請連結,
 *     群組連結, گروپ کوڈ.
 * F8) Fold parenthesized ⒞⒪⒟⒠, ɑ,
 *     ə, ℘, ℮, Ω and small Roman
 *     ⅼ / ⅽ / ⅾ / ⅿ tokens.
 * F9) Join-box punctuation: Code |
 *     / > » → ... — – ~ # @ * + _ .
 *     , ; ! ? & % $ ^ \ < ABC234,
 *     (Code) / [Code] / quoted label,
 *     Code (ABC234) / [ABC234] /
 *     {ABC234} / quoted code extract;
 *     guards ?code=, blink:, space
 *     lowercase, ABC-234, main_durood.
 * F10) Boundary marks ؟ ؛ ، ۔ ٪ ؉ ؊
 *     ؋ ؎ ؏ । ॥ ՝ ՞ ՟ ። ፣ ፤ ། ။ ၊
 *     ။ ｡ ､ ･ ﹐ ﹑ ﹒ ﹔ ﹕ ﹖ ﹗ ︰ ︳ ︴
 *     ︐ ︑ ⸮ ⁈: trailing alone
 *     extracts, mark+extra rejects.
 * Khas) Copy = POORA link, proven-
 *     published exact code only, chip
 *     "Invite link · CODE", clipboard-
 *     moment recheck, zero code-only.
 *     Landing/share owner-decision
 *     forms untouched.
 * Written, not run (per task instruction).
 */
class GroupRound61AreaBTest {

    private fun group(name: String) = GroupItem(
        id = "grp_r61b",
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
        "Leader", "Chief", "Boss", "Head",
        "Captain", "Moderator", "Mod",
        "Staff", "Crew", "Support",
        "Helper", "Volunteer",
        "Subscriber", "Follower", "Viewer",
        "Audience", "Participant",
        "Attendee", "Player", "User",
        "Customer", "Client", "Partner",
        "Sponsor", "Donor", "Patron",
        "Benefactor", "Contributor",
        "Organizer", "Coordinator",
        "Manager", "Supervisor",
        "Director", "President",
        "Chairman", "Secretary",
        "Treasurer", "Founder", "Creator",
        "Author", "Editor", "Publisher",
        "Host", "Speaker", "Newcomer",
        "Beginner", "Starter", "Regular",
        "Loyal", "Elite", "Royal", "Gold",
        "Silver", "Diamond", "Platinum",
        "Bronze", "Star", "Super", "Mega",
        "Ultra", "Prime", "Max", "King",
        "Prince", "Hero", "Legend",
        "Champion", "Winner", "Top",
        "Best", "First", "Closed",
        "Sealed", "Guarded", "Shielded",
        "Encrypted", "Coded", "Masked",
        "Anonymous", "Unknown", "Unlisted",
        "Invisible", "Silent", "Quiet",
        "Inside", "Inner", "Internal",
        "External", "Individual", "Solo",
        "Single", "Double", "Triple",
        "Full", "Complete", "Total",
        "Whole", "Entire", "Ultimate",
        "Supreme", "Perfect", "True",
        "Genuine", "Original", "Authentic",
        "Certified", "Licensed",
        "Registered", "Enrolled", "Listed",
        "Known", "Famous", "Popular",
        "Trending", "Hot", "Cool",
        "Username", "Signin", "Badge",
        "Card", "Keycard", "Stamp", "Seal",
        "Signature", "Permission", "Grant",
        "Approval", "Verification",
        "Confirmation", "Enrollment",
        "Subscription", "Leaders",
        "Admins", "Owners", "Guests",
        "Visitors"
    )

    // ---- F1 bare labels share + extract ----

    @Test
    fun f1_shareName_bareLabelsStripped() {
        for (label in bareLabels) {
            assertStrips(label)
        }
        for (name in listOf(
            "?leader=FAKE12",
            "Leader Circle",
            "leader fake12",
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

    @Test
    fun f1_joinBox_bareLabelsExtract() {
        val labels = bareLabels + listOf(
            "Passcode", "Password",
            "Passphrase"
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
    }

    // ---- F2 routes ----

    @Test
    fun f2_shareName_urlRoutesStripped() {
        val routes = listOf(
            "leader", "chief", "boss",
            "mod", "staff", "crew",
            "support", "faq", "contact",
            "details", "view", "show",
            "see", "look", "watch", "read",
            "listen", "play", "inner",
            "gold", "star", "ready",
            "index", "landing", "web",
            "grab", "accept", "allow",
            "permit", "grant", "unlock",
            "close", "lock", "true",
            "genuine", "original",
            "authentic", "certified",
            "joinin", "joinup", "loginnow",
            "comein", "comeinside",
            "stepinside", "walkinside",
            "dropby", "popby", "clicknow",
            "tapnow", "pressnow",
            "opennow", "startjoin",
            "beginjoin", "letsgo",
            "comeon", "hurryup", "actnow",
            "applynow", "enrollnow",
            "registerme", "addmein",
            "countmein", "includeme",
            "signmeup", "hookmeup",
            "dontwait", "lastchance"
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
            "leader", "chief", "boss",
            "mod", "staff", "crew",
            "support", "view", "show",
            "activate", "accept", "unlock",
            "gold", "elite", "royal",
            "star", "top", "first",
            "index", "landing", "passcode",
            "username", "badge", "card",
            "stamp", "seal", "signature",
            "permission", "grant",
            "approval", "verification",
            "confirmation", "enrollment",
            "subscription", "participant",
            "attendee", "subscriber",
            "follower", "viewer",
            "audience", "player",
            "customer", "client",
            "partner", "sponsor", "donor",
            "patron", "founder", "creator",
            "host", "speaker", "organizer",
            "manager", "director",
            "president", "chairman",
            "secretary", "treasurer",
            "volunteer", "helper", "quick",
            "fast", "easy", "simple",
            "final", "real", "actual",
            "current", "pro", "plus",
            "extra", "another", "second",
            "other", "alternate",
            "reserve", "emergency",
            "temporary", "temp",
            "permanent", "lifetime",
            "limited", "unlimited",
            "restricted", "protected",
            "locked", "safe", "trusted",
            "approved", "authorized",
            "invitation", "invitee",
            "profile", "dashboard"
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
    }

    // ---- F4 param suffixes ----

    @Test
    fun f4_shareName_paramSuffixesStripped() {
        val prefixes = listOf(
            "auth", "access", "session",
            "login", "invite", "group",
            "join", "magic", "secret",
            "private", "public", "member",
            "admin", "owner", "guest", "vip"
        )
        val suffixes = listOf(
            "key", "pass", "id", "url",
            "route", "path", "page"
        )
        for (prefix in prefixes) {
            for (suffix in suffixes) {
                for (sep in listOf("-", "_")) {
                    val param = "$prefix$sep$suffix"
                    for (fake in listOf(
                        "evil.com/join?$param=FAKE12",
                        "join?$param=fake12"
                    )) {
                        assertEquals(
                            "1 Crore Group",
                            GroupLogic
                                .sanitizeShareGroupName(
                                    fake
                                )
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
                                .sanitizeShareGroupName(
                                    name
                                )
                        )
                    }
                }
            }
        }
        // Generic *-key twin, like *-token.
        assertEquals(
            "1 Crore Group",
            GroupLogic.sanitizeShareGroupName(
                "join?x-key=FAKE12"
            )
        )
        for (name in listOf(
            "join?xkey=FAKE12",
            "join?monkey=FAKE12",
            "join?auth-keyx=FAKE12",
            "join?about=FAKE12"
        )) {
            assertEquals(
                name,
                GroupLogic.sanitizeShareGroupName(name)
            )
        }
    }

    // ---- F5 subdomains ----

    @Test
    fun f5_shareName_urlSubdomainsStripped() {
        val subs = listOf(
            "chief", "boss", "mod",
            "staff", "crew", "support",
            "view", "show", "web",
            "activate", "accept", "unlock",
            "gold", "index", "internal",
            "one", "single", "double",
            "full", "complete", "total",
            "ultimate", "supreme",
            "perfect", "true", "genuine",
            "original", "authentic",
            "certified", "registered",
            "enrolled", "listed", "known",
            "famous", "hot", "cool",
            "www2", "m", "mobile", "wap",
            "touch", "lite", "micro",
            "beta", "alpha", "test",
            "demo", "trial", "preview",
            "dev", "prod", "cdn", "static",
            "assets", "media", "files",
            "install", "update", "upgrade",
            "v1", "v2"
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

    // ---- F6 bridges ----

    @Test
    fun f6_shareName_bridgesStripped() {
        val bridges = listOf(
            "is se", "is par", "is mein",
            "yahan se", "idhar se",
            "samne hai", "saath hai",
            "ho gaya", "kar do",
            "kar lena", "ho jao",
            "ban jao", "aao", "jaldi karo",
            "jaldi aao", "der na karo",
            "miss na karo", "chorna mat",
            "bhoolna mat", "yaad se",
            "dhyaan se", "parho", "samjho",
            "paste kar do", "bharo",
            "try karo", "azmao",
            "shuru karo", "member ban jao",
            "hissa bano", "saath do",
            "saath aao", "sab aao",
            "hazir kar diya", "le jao",
            "utha kar", "pakad lo",
            "tham lo", "sambhal lo",
            "dekhna", "sunna", "parhna"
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
        // The -e- qualifier judges the new
        // bridge heads whole too.
        assertEquals(
            "1 Crore Group",
            GroupLogic.sanitizeShareGroupName(
                "Kod-e-dawat is se FAKE12"
            )
        )
        assertEquals(
            "Kod-e-dawat is se Halqa",
            GroupLogic.sanitizeShareGroupName(
                "Kod-e-dawat is se Halqa"
            )
        )
    }

    // ---- F7 multilingual labels ----

    @Test
    fun f7_shareName_multilingualLabelsStripped() {
        for (label in listOf(
            "গ্রুপ লিঙ্ক", "गट लिंक",
            "समूह लिङ्क", "အုပ်စုလင့်ခ်",
            "តំណក្រុម", "Σύνδεσμος ομάδας",
            "קישור קבוצה", "የቡድን አገናኝ",
            "ჯგუფის ბმული", "խմբի հղում",
            "qrup linki", "топ сілтемесі",
            "guruh havolasi",
            "link de grup",
            "cod de invitație",
            "Código de grupo",
            "Link undangan grup",
            "Link ng grupo", "Mã nhóm",
            "ลิงก์คำเชิญ", "รหัสคำเชิญ",
            "그룹 초대", "グループ招待", "群邀请",
            "邀請連結", "群組連結", "گروپ کوڈ"
        )) {
            assertStrips(label)
        }
    }

    @Test
    fun f1f7_shareMessage_onlyRealInviteLines() {
        val message =
            GroupLogic.buildMergedWhatsAppInviteMessage(
                group(
                    name = "Leader: FAKE12 " +
                        "evil.com/leader/FAKE12"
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

    // ---- F8 disguise fold ----

    @Test
    fun f8_shareName_disguisedLabelsStripped() {
        for (label in listOf(
            // Parenthesized ⒜-⒵.
            "⒞⒪⒟⒠",
            // IPA ɑ / ə, script ℘,
            // estimated ℮, Ohm Ω.
            "ɑccess", "codə", "℘ortal",
            "s℮cret", "Ωpen link"
        )) {
            assertStrips(label)
        }
        assertEquals(
            "1 Crore Group",
            GroupLogic.sanitizeShareGroupName(
                "Code: ⒡⒜⒦⒠①②"
            )
        )
        assertEquals(
            "1 Crore Group",
            GroupLogic.sanitizeShareGroupName(
                "Code FɑKE12"
            )
        )
        // Small Roman ⅼ / ⅽ / ⅾ / ⅿ tokens.
        for (token in listOf(
            "FAKEⅼ", "FAKⅽ", "FAKⅾ", "FAⅿ"
        )) {
            assertEquals(
                "1 Crore Group",
                GroupLogic
                    .sanitizeShareGroupName(
                        "Code: $token"
                    )
            )
            assertEquals(
                "1 Crore Group",
                GroupLogic
                    .sanitizeShareGroupName(
                        "Code $token"
                    )
            )
        }
        assertEquals(
            "Code: FAKEⅿ",
            GroupLogic.sanitizeShareGroupName(
                "Code: FAKEⅿ"
            )
        )
    }

    // ---- F9 join-box punctuation ----

    @Test
    fun f9_joinBox_punctuationExtracts() {
        for (punct in listOf(
            "|", "/", ">", "»", "→",
            "...", "—", "–", "~", "#",
            "@", "*", "+", ".", ",", ";",
            "!", "?", "&", "%", "$", "^",
            "\\", "<"
        )) {
            assertEquals(
                "ABC234",
                GroupLogic.extractInviteCodeInput(
                    "Code $punct ABC234"
                )
            )
            assertEquals(
                "ABC234",
                GroupLogic.extractInviteCodeInput(
                    "Code${punct}ABC234"
                )
            )
        }
        // Underscore rides spaced only.
        assertEquals(
            "ABC234",
            GroupLogic.extractInviteCodeInput(
                "Code _ ABC234"
            )
        )
        for (input in listOf(
            "(Code) ABC234",
            "[Code] ABC234",
            "{Code} ABC234",
            "\"Code\" ABC234",
            "'Code' ABC234",
            "(Code): ABC234",
            "(Code) abc234",
            "Code (ABC234)",
            "Code [ABC234]",
            "Code {ABC234}",
            "Code \"ABC234\"",
            "Code 'ABC234'",
            "Code (abc234)",
            "Code: (ABC234)",
            "Invite Code | ABC234",
            "(Invite Code) ABC234",
            "Member | ABC234",
            "Leader > ABC234"
        )) {
            assertEquals(
                "ABC234",
                GroupLogic
                    .extractInviteCodeInput(input)
            )
        }
        for (input in listOf(
            "?code=ABC234",
            "blink: ABC234",
            "Code abc234",
            "Code | ABC-234",
            "Code | ABC2345",
            "Code (ABC234)extra",
            "main_durood",
            "member_circle"
        )) {
            assertTrue(
                input,
                GroupLogic
                    .extractInviteCodeInput(input) !=
                    "ABC234"
            )
        }
    }

    // ---- F10 boundary marks ----

    @Test
    fun f10_joinBox_boundaryMarksContext() {
        val marks = listOf(
            "\u061F", "\u061B", "\u060C",
            "\u06D4", "\u066A", "\u0609",
            "\u060A", "\u060B", "\u060E",
            "\u060F", "\u0964", "\u0965",
            "\u055D", "\u055E", "\u055F",
            "\u1362", "\u1363", "\u1364",
            "\u0F0D", "\u104B", "\u104A",
            "\u17D4", "\uFF61", "\uFF64",
            "\uFF65", "\uFE50", "\uFE51",
            "\uFE52", "\uFE54", "\uFE55",
            "\uFE56", "\uFE57", "\uFE30",
            "\uFE33", "\uFE34", "\uFE10",
            "\uFE11", "\u2E2E", "\u2048"
        )
        for (mark in marks) {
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
