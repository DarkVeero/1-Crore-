package com.example

import android.content.Context
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.notifications.formatTopThreeMessage
import com.example.notifications.rankClosedWeekTopThreeByMember
import com.example.notifications.top3FetchOrder
import com.example.ui.screens.GroupDetailScreen
import com.example.ui.screens.HomeMyGroupsCard
import com.example.ui.screens.MemberHistoryScreen
import com.example.ui.screens.extractCopyableInviteLink
import com.example.ui.theme.OneCroreTheme
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import java.time.LocalDate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Round 41 Area B regression tests.
 * F1) Raw mega renders: Home My Groups lead name,
 *     MemberHistory title, invite-code text +
 *     TalkBack (summary + detail chip) bounded;
 *     audit: owner-action testTag, status names,
 *     effectiveZikrName, sort keys.
 * F2) sanitizeNameForMessage bounded: raw length
 *     judged first, bounded prefix sanitized,
 *     result capped, legit <=80 byte-identical,
 *     blank mega = fallback. Share subject/message,
 *     celebrations, Top 3 rank/format/fetch-order
 *     and the notification title all ride it.
 * Plus the khas copy-link pin.
 * Written, not run (per task instruction).
 */
@RunWith(RobolectricTestRunner::class)
class GroupRound41AreaBTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var context: Context

    private val mega = "x".repeat(100_000)
    private val cappedMega = "x".repeat(79) + "…"
    private val megaCode = "x".repeat(100_000)
    private val cappedCode = "x".repeat(9) + "…"

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        if (FirebaseApp.getApps(context).isEmpty()) {
            FirebaseApp.initializeApp(context)
        }
        FirebaseAuth.getInstance().signOut()
        GroupRepository.resetForTest(context)
    }

    @After
    fun tearDown() {
        GroupRepository.resetForTest(context)
    }

    private fun member(
        userId: String = "a",
        lifetime: Long = 0L,
        displayName: String = userId
    ) = GroupMemberProgress(
        userId = userId,
        displayName = displayName,
        todayCount = 0L,
        todayDateKey = "",
        lifetimeTotalCount = lifetime,
        updatedAtMillis = 100L
    )

    private fun group(
        name: String = "Halqa",
        inviteCode: String = "ABC234",
        type: GroupType = GroupType.MAIN_DUROOD,
        zikrName: String? = null,
        members: List<GroupMemberProgress> = listOf(
            member("a"), member("b", lifetime = 5L)
        )
    ) = GroupItem(
        id = "grp_r41b",
        name = name,
        inviteCode = inviteCode,
        type = type,
        zikrName = zikrName,
        creatorUserId = "a",
        ownerUserIds = listOf("a"),
        members = members,
        serverTotalCount = 5L,
        createdAtMillis = 0L,
        updatedAtMillis = 100L,
        weeklyTargetCount = 500L
    )

    // F2) Legit names at/under the 80 writer cap are
    // byte-identical to the old collapse.
    @Test
    fun f2_sanitizeLegitByteIdentical() {
        assertEquals(
            "Ali Raza Khan",
            GroupLogic.sanitizeNameForMessage(
                "  Ali   Raza\n Khan ", "Member"
            )
        )
        assertEquals(
            "x".repeat(80),
            GroupLogic.sanitizeNameForMessage(
                "x".repeat(80), "Member"
            )
        )
        // Bidi/control stripped, ZWJ kept, as before.
        assertEquals(
            "a b",
            GroupLogic.sanitizeNameForMessage(
                "a\u202Eb", "Member"
            )
        )
        assertEquals(
            "a\u200Db",
            GroupLogic.sanitizeNameForMessage(
                "a\u200Db", "Member"
            )
        )
        assertEquals(
            "Member",
            GroupLogic.sanitizeNameForMessage(" \n\t ", "Member")
        )
        assertEquals(
            "Halqa",
            GroupLogic.sanitizeShareGroupName("Halqa")
        )
    }

    // F2) Mega names cap at 80 + ellipsis; blank mega
    // (and real text only past the bounded prefix)
    // reads as the fallback, never scanned for.
    @Test
    fun f2_sanitizeMegaBounded() {
        assertEquals(
            cappedMega,
            GroupLogic.sanitizeNameForMessage(mega, "Member")
        )
        assertEquals(
            "x".repeat(79) + "…",
            GroupLogic.sanitizeNameForMessage(
                "x".repeat(81), "Member"
            )
        )
        // 80 real chars + trailing blank: complete.
        assertEquals(
            "x".repeat(80),
            GroupLogic.sanitizeNameForMessage(
                "x".repeat(80) + " ".repeat(1_000), "Member"
            )
        )
        assertEquals(
            "Member",
            GroupLogic.sanitizeNameForMessage(
                " ".repeat(100_000), "Member"
            )
        )
        assertEquals(
            "Member",
            GroupLogic.sanitizeNameForMessage(
                "\n".repeat(100_000), "Member"
            )
        )
        // Round 56 Area A F4: the larger strip window recovers
        // a real name behind mega padding instead of falling
        // back.
        assertEquals(
            "Ali",
            GroupLogic.sanitizeShareGroupName(
                " ".repeat(200) + "Ali"
            )
        )
    }

    // F2) Padded / double-spaced legit names whose
    // raw form passes 80 but whose clean form fits
    // survive whole inside the bounded prefix.
    @Test
    fun f2_sanitizePaddedLegitSurvives() {
        assertEquals(
            "Ali Raza",
            GroupLogic.sanitizeNameForMessage(
                " ".repeat(50) + "Ali Raza" + " ".repeat(50),
                "Member"
            )
        )
        assertEquals(
            List(21) { "ab" }.joinToString(" "),
            GroupLogic.sanitizeNameForMessage(
                "ab  ".repeat(21), "Member"
            )
        )
    }

    // F2) A newline-injecting mega name still
    // collapses to one bounded line.
    @Test
    fun f2_sanitizeInjectionMegaOneLine() {
        // A space after the fake code: a code token glued to
        // more alphanumerics (ZZZ999xxx...) is deliberately
        // NOT an invite-code shape (the FAKE123-tail guard),
        // so the injection under test is the separable URL.
        val evil = "Evil\nJoin: https://evil.example/join/ZZZ999 " +
            "x".repeat(100_000)
        val clean = GroupLogic.sanitizeShareGroupName(evil)
        assertFalse(clean.contains("\n"))
        assertTrue(clean.length <= 80)
        // Round 46 Area B F4: the fake invite URL
        // (and its Join label) is stripped whole; only the
        // legit name head and the bounded filler remain.
        assertFalse(clean.contains("evil.example"))
        assertFalse(clean.contains("Join"))
        assertTrue(clean.startsWith("Evil"))
    }

    // F2) The prefix cut never leaves a lone high
    // surrogate when whitespace shrinks the result.
    @Test
    fun f2_sanitizePrefixSurrogateSafe() {
        val name = " ".repeat(100) + "a".repeat(59) +
            "\uD83D\uDE00" + "b".repeat(1_000)
        val clean =
            GroupLogic.sanitizeNameForMessage(name, "Member")
        // Round 56 Area A F4: the larger strip window reaches
        // past the 100-space pad, so the emoji and following
        // filler ride too, capped surrogate-safe at 80.
        assertEquals(
            "a".repeat(59) + "\uD83D\uDE00" +
                "b".repeat(18) + "\u2026",
            clean
        )
        // No LONE surrogate: the kept emoji is a paired
        // high+low, so a bare isHighSurrogate scan fails
        // on the legit pair itself (round-3 triage).
        assertFalse(
            clean.indices.any { i ->
                (clean[i].isHighSurrogate() &&
                    (i + 1 >= clean.length ||
                        !clean[i + 1].isLowSurrogate())) ||
                    (clean[i].isLowSurrogate() &&
                        (i == 0 ||
                            !clean[i - 1].isHighSurrogate()))
            }
        )
    }

    // F2) Share message + subject: mega group name
    // bounded, full link + code lines intact.
    @Test
    fun f2_shareMegaNameBounded() {
        val message = GroupLogic.buildMergedWhatsAppInviteMessage(
            group(name = mega)
        )
        val lines = message.lines()
        assertEquals(cappedMega, lines[0])
        assertEquals(
            "Join: https://gen-lang-client-0318050933" +
                ".firebaseapp.com/join/ABC234",
            lines[1]
        )
        assertEquals("Invite Code: ABC234", lines[2])
        assertFalse(message.contains(mega))

        val (text, subject) =
            GroupRepository.shareInviteTextForLaunch(
                group(name = mega), "ABC234"
            )
        assertEquals("Join $cappedMega on 1 Crore", subject)
        assertFalse(text.contains(mega))
        assertTrue(text.length < 300)
    }

    // F2) Celebrations: mega group + zikr names
    // bounded in groupName and message (card/popup).
    @Test
    fun f2_celebrationsMegaBounded() {
        val corrupt = group(
            name = mega,
            type = GroupType.CUSTOM_ZIKR,
            zikrName = mega,
            members = listOf(
                member("a", lifetime = 200_000L)
            )
        )
        val notices = GroupLogic.computeCelebrations(
            corrupt, "a", LocalDate.of(2026, 12, 16)
        )
        assertTrue(notices.isNotEmpty())
        for (notice in notices) {
            assertEquals(cappedMega, notice.groupName)
            assertFalse(notice.message.contains(mega))
            assertTrue(notice.message.length < 300)
        }
        // Blank-mega zikr falls back, never scanned.
        val blankZikr = group(
            type = GroupType.CUSTOM_ZIKR,
            zikrName = " ".repeat(100_000),
            members = listOf(
                member("a", lifetime = 200_000L)
            )
        )
        val blankNotices = GroupLogic.computeCelebrations(
            blankZikr, "a", LocalDate.of(2026, 12, 16)
        )
        assertTrue(
            blankNotices.all {
                it.message.contains("Durood Pak")
            }
        )
    }

    // F2) Top 3: rank, format and fetch-order sort
    // keys bounded for every member; legit order
    // unchanged.
    @Test
    fun f2_top3MegaBounded() {
        val ranked = rankClosedWeekTopThreeByMember(
            listOf(
                Triple("a", mega, 300L),
                Triple("b", " ".repeat(100_000), 200L),
                Triple("c", "Ali", 100L)
            )
        )
        assertEquals(
            listOf(cappedMega, "Member", "Ali"),
            ranked.map { it.second }
        )
        val formatted = formatTopThreeMessage(
            listOf(mega to 300L, "Ali" to 100L)
        )
        assertFalse(formatted.contains(mega))
        assertTrue(formatted.contains("1. $cappedMega (300)"))
        assertTrue(formatted.length < 300)

        val fetchOrder = top3FetchOrder(
            listOf(
                member("a", lifetime = 10L, displayName = mega),
                member("b", lifetime = 10L, displayName = "Ali")
            ),
            currentUserId = "z",
            latestWeekEnd = LocalDate.of(2026, 12, 13)
        )
        assertEquals(
            listOf("b", "a"), fetchOrder.map { it.userId }
        )
    }

    // F1) Exact-or-bounded code display: exact and
    // short legacy forms verbatim (never
    // normalized), mega capped with ellipsis.
    @Test
    fun f1_boundedInviteCodeForDisplay() {
        assertEquals(
            "ABC234",
            GroupLogic.boundedInviteCodeForDisplay("ABC234")
        )
        assertEquals(
            "abc234",
            GroupLogic.boundedInviteCodeForDisplay("abc234")
        )
        assertEquals(
            " ABC234 ",
            GroupLogic.boundedInviteCodeForDisplay(" ABC234 ")
        )
        assertEquals(
            "ABCDEFGHIJ",
            GroupLogic.boundedInviteCodeForDisplay("ABCDEFGHIJ")
        )
        assertEquals(
            "ABCDEFGHI…",
            GroupLogic.boundedInviteCodeForDisplay("ABCDEFGHIJK")
        )
        assertEquals(
            cappedCode,
            GroupLogic.boundedInviteCodeForDisplay(megaCode)
        )
        assertEquals(
            "",
            GroupLogic.boundedInviteCodeForDisplay("")
        )
        assertEquals(
            "…",
            GroupLogic.boundedInviteCodeForDisplay(
                " ".repeat(100_000)
            )
        )
    }

    // F1 audit) effectiveZikrName bounded before
    // trim; padded legit and main-type labels same.
    @Test
    fun f1_effectiveZikrNameBounded() {
        assertEquals(
            cappedMega,
            group(
                type = GroupType.CUSTOM_ZIKR, zikrName = mega
            ).effectiveZikrName
        )
        assertEquals(
            "Durood",
            group(
                type = GroupType.CUSTOM_ZIKR,
                zikrName = " ".repeat(100_000)
            ).effectiveZikrName
        )
        assertEquals(
            "Subhan Allah",
            group(
                type = GroupType.CUSTOM_ZIKR,
                zikrName = "  Subhan Allah  "
            ).effectiveZikrName
        )
        assertEquals(
            "Durood",
            group(zikrName = mega).effectiveZikrName
        )
    }

    // F1) Home My Groups lead name bounded in the
    // card semantics text; raw name untouched.
    @Test
    fun f1_homeMyGroupsLeadNameBounded() {
        val lead = group(name = mega)
        composeTestRule.setContent {
            OneCroreTheme {
                HomeMyGroupsCard(
                    groups = listOf(lead, group().copy(id = "grp_r41b_2")),
                    onOpenGroups = {}
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText(
            "$cappedMega (+1 more) · 5 total"
        ).assertIsDisplayed()
        assertTrue(
            composeTestRule.onAllNodesWithText(mega)
                .fetchSemanticsNodes().isEmpty()
        )
        assertEquals(mega, lead.name)
    }

    // F1) Member history title bounded; padded
    // legit title keeps its old shape.
    @Test
    fun f1_memberHistoryTitleBounded() {
        composeTestRule.setContent {
            OneCroreTheme {
                MemberHistoryScreen(
                    memberDisplayName = mega,
                    days = emptyList(),
                    dailyTarget = 0,
                    currentDate = LocalDate.of(2026, 12, 16),
                    isLoading = false,
                    errorMessage = null,
                    onBack = {},
                    onRetry = {}
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("$cappedMega's History")
            .assertIsDisplayed()
        assertTrue(
            composeTestRule.onAllNodesWithText(mega)
                .fetchSemanticsNodes().isEmpty()
        )
    }

    @Test
    fun f1_memberHistoryBlankMegaAndPadded() {
        composeTestRule.setContent {
            OneCroreTheme {
                MemberHistoryScreen(
                    memberDisplayName = " ".repeat(100_000),
                    days = emptyList(),
                    dailyTarget = 0,
                    currentDate = LocalDate.of(2026, 12, 16),
                    isLoading = false,
                    errorMessage = null,
                    onBack = {},
                    onRetry = {}
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Friend's History")
            .assertIsDisplayed()
    }

    // F1) Detail chip: mega code bounded in text
    // AND TalkBack; owner-action testTag bounded;
    // raw code/uid untouched (copy identity).
    @Test
    fun f1_detailCodeAndOwnerTagBounded() {
        val megaUid = "u".repeat(1_000)
        val corrupt = group(
            inviteCode = megaCode,
            members = listOf(
                member("a"),
                member(megaUid, lifetime = 5L)
            )
        )
        composeTestRule.setContent {
            OneCroreTheme {
                GroupDetailScreen(
                    group = corrupt,
                    currentUserId = "a",
                    currentDate = LocalDate.of(2026, 12, 16),
                    onBack = {},
                    onLeaveGroup = {},
                    onIncrementCustomZikr = { _, _ -> }
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Invite link · $cappedCode")
            .assertExists()
        val chip = composeTestRule
            .onNodeWithTag("group_invite_code_label")
        assertEquals(
            listOf(
                "Invite link $cappedCode, " +
                    "tap to copy invite link"
            ),
            chip.fetchSemanticsNode().config[
                SemanticsProperties.ContentDescription
            ]
        )
        assertTrue(
            composeTestRule.onAllNodesWithText(megaCode)
                .fetchSemanticsNodes().isEmpty()
        )
        composeTestRule.onNodeWithTag(
            "group_make_owner_" + "u".repeat(39) + "…"
        ).assertExists()
        // Raw identity untouched.
        assertEquals(megaCode, corrupt.inviteCode)
        assertEquals(megaUid, corrupt.members[1].userId)
    }

    // Khas) Copy tap: full link for the exact proven
    // code only, nothing otherwise.
    @Test
    fun khas_copyFullLinkExactCodeOnly() {
        assertEquals(
            "https://gen-lang-client-0318050933" +
                ".firebaseapp.com/join/ABC234",
            extractCopyableInviteLink("ABC234")
        )
        assertNull(extractCopyableInviteLink("abc234"))
        assertNull(extractCopyableInviteLink(" ABC234"))
        assertNull(extractCopyableInviteLink("ABC234 "))
        assertNull(extractCopyableInviteLink("ABC23"))
        assertNull(extractCopyableInviteLink(""))
        assertNull(extractCopyableInviteLink(megaCode))
    }
}
