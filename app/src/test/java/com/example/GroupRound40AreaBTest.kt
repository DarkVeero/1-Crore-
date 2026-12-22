package com.example

import android.content.Context
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import com.example.floating.FloatingBubbleUiState
import com.example.floating.FloatingCounterBubbleComposable
import com.example.floating.FloatingCounterManager
import com.example.floating.FloatingTargetMode
import com.example.floating.OneCroreFloatingBubbleView
import com.example.groups.GroupItem
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.groups.MemberHistoryDoc
import com.example.ui.screens.GroupDetailScreen
import com.example.ui.screens.GroupHistoryScreen
import com.example.ui.screens.extractCopyableInviteLink
import com.example.ui.screens.groupHistoryDeferredNote
import com.example.ui.theme.OneCroreTheme
import com.example.widget.WidgetAndFloatingBridge
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import java.time.LocalDate
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Round 40 Area B regression tests.
 * F1) Group history screen silently partial past the
 *     period-fetch cap — deferred count now reaches
 *     it and the same partial note renders.
 * F2) Local duplicate member rows: first-4-per-uid
 *     cap crowded the newest 5th duplicate out of
 *     decode; best row per uid merges during scan.
 * Plus the Area A flag: floating pill group name
 * a11y/canvas + GroupsScreens group-name render/
 * a11y/testTag sites bounded (80 + ellipsis), raw
 * identity untouched.
 * Plus the khas copy-link pin.
 * Written, not run (per task instruction).
 */
@RunWith(RobolectricTestRunner::class)
class GroupRound40AreaBTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var context: Context

    private val mega = "x".repeat(100_000)
    private val cappedMega = "x".repeat(79) + "\u2026"

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        TestAuthSeed.clear()
        if (FirebaseApp.getApps(context).isEmpty()) {
            FirebaseApp.initializeApp(context)
        }
        FirebaseAuth.getInstance().signOut()
        GroupRepository.resetForTest(context)
        FloatingCounterManager.resetForTest(context)
    }

    @After
    fun tearDown() {
        TestAuthSeed.clear()
        FloatingCounterManager.resetForTest(context)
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
        members: List<GroupMemberProgress> = listOf(
            member("a"), member("b", lifetime = 5L)
        )
    ) = GroupItem(
        id = "grp_r40b",
        name = name,
        inviteCode = "ABC234",
        type = GroupType.MAIN_DUROOD,
        creatorUserId = "a",
        ownerUserIds = listOf("a"),
        members = members,
        serverTotalCount = 5L,
        createdAtMillis = 0L,
        updatedAtMillis = 100L,
        weeklyTargetCount = 500L
    )

    // F1) Note text: only a positive deferred count
    // reads partial; zero/negative stays silent.
    @Test
    fun f1_deferredNoteText() {
        assertNull(groupHistoryDeferredNote(0))
        assertNull(groupHistoryDeferredNote(-3))
        assertEquals(
            "Period counts may be incomplete: " +
                "7 members are not loaded yet.",
            groupHistoryDeferredNote(7)
        )
    }

    // F1) History screen with deferred members shows
    // the partial note beside the (understated) days,
    // and the corrupt mega group name subtitle is
    // bounded; with nothing deferred no note renders.
    @Test
    fun f1_historyScreenShowsDeferredNote() {
        val today = LocalDate.of(2026, 12, 16)
        val histories = mapOf(
            "b" to MemberHistoryDoc(
                userId = "b",
                displayName = "b",
                days = mapOf(today.toString() to 5L)
            )
        )
        composeTestRule.setContent {
            OneCroreTheme {
                GroupHistoryScreen(
                    group = group(name = mega),
                    currentDate = today,
                    histories = histories,
                    isLoading = false,
                    errorMessage = null,
                    deferredMemberCount = 7,
                    isOwner = true,
                    currentUserId = "a",
                    onBack = {},
                    onRetry = {}
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule
            .onNodeWithTag("group_history_deferred_note")
            .assertIsDisplayed()
        composeTestRule.onNodeWithText(
            "Period counts may be incomplete: " +
                "7 members are not loaded yet."
        ).assertIsDisplayed()
        // Bounded subtitle, never the mega name whole.
        composeTestRule.onNodeWithText(cappedMega).assertExists()
        assertTrue(
            composeTestRule.onAllNodesWithText(mega)
                .fetchSemanticsNodes().isEmpty()
        )
    }

    @Test
    fun f1_historyScreenNoDeferredNoNote() {
        val today = LocalDate.of(2026, 12, 16)
        composeTestRule.setContent {
            OneCroreTheme {
                GroupHistoryScreen(
                    group = group(),
                    currentDate = today,
                    histories = emptyMap(),
                    isLoading = false,
                    errorMessage = null,
                    deferredMemberCount = 0,
                    isOwner = true,
                    currentUserId = "a",
                    onBack = {},
                    onRetry = {}
                )
            }
        }
        composeTestRule.waitForIdle()
        assertTrue(
            composeTestRule
                .onAllNodesWithTag("group_history_deferred_note")
                .fetchSemanticsNodes().isEmpty()
        )
    }

    // F1) Even the empty state is partial when members
    // deferred — "No counts yet" must not read complete.
    @Test
    fun f1_historyEmptyStateStillPartial() {
        val today = LocalDate.of(2026, 12, 16)
        composeTestRule.setContent {
            OneCroreTheme {
                GroupHistoryScreen(
                    group = group(
                        members = listOf(member("a"), member("b"))
                    ),
                    currentDate = today,
                    histories = emptyMap(),
                    isLoading = false,
                    errorMessage = null,
                    deferredMemberCount = 3,
                    isOwner = false,
                    currentUserId = "a",
                    onBack = {},
                    onRetry = {}
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule
            .onNodeWithTag("group_history_deferred_note")
            .assertIsDisplayed()
        composeTestRule.onNodeWithText("No counts yet")
            .assertIsDisplayed()
    }

    private fun rowJson(
        userId: String,
        lifetime: Long,
        updatedAt: Long,
        displayName: String = userId,
        joinedAt: Long = 0L,
        stamps: List<String> = emptyList()
    ): JSONObject = JSONObject().apply {
        put("userId", userId)
        put("displayName", displayName)
        put("todayCount", 0L)
        put("todayDateKey", "")
        put("lifetimeTotalCount", lifetime)
        put("weeklyCount", 0L)
        put("weeklyDateKey", "")
        put("updatedAtMillis", updatedAt)
        if (joinedAt > 0L) put("joinedAtMillis", joinedAt)
        if (stamps.isNotEmpty()) {
            put("statsPushStamps", JSONArray(stamps))
        }
    }

    private fun groupJsonWithMembers(
        rows: List<JSONObject>
    ): JSONObject {
        val obj = JSONObject(
            GroupRepository.encodeGroupForBackup(group()).toString()
        )
        obj.put("members", JSONArray(rows))
        return obj
    }

    // F2) Sole creator, five duplicate rows: the newest
    // (5th, a deliberate reduction) wins — the old
    // first-4 cap kept the stale row and lost the
    // newest write. Joined date, real name and push
    // stamps still merge in from the losers.
    @Test
    fun f2_newestFifthDuplicateWinsDecode() {
        val base = 1_700_000_000_000L
        val decoded = GroupRepository.decodeGroupFromBackup(
            groupJsonWithMembers(
                listOf(
                    // Placeholder-name rows: only a blank/"Friend"
                    // winner inherits the losers' real name, so
                    // the non-Rza rows must not carry a real
                    // name of their own (the rowJson default is
                    // the userId, which is a real name to the
                    // merge and rightly wins as the newer row).
                    rowJson(
                        "a", 900L, base + 1_000L,
                        displayName = "Friend",
                        joinedAt = base - 50_000L
                    ),
                    rowJson(
                        "a", 900L, base + 2_000L,
                        displayName = "Friend",
                        stamps = listOf("stamp-1")
                    ),
                    rowJson(
                        "a", 900L, base + 3_000L,
                        displayName = "Rza"
                    ),
                    rowJson(
                        "a", 900L, base + 4_000L,
                        displayName = "Friend"
                    ),
                    rowJson(
                        "a", 10L, base + 5_000L,
                        displayName = "Friend",
                        joinedAt = base - 10_000L,
                        stamps = listOf("stamp-2")
                    )
                )
            )
        )
        assertNotNull(decoded)
        val members = decoded!!.members
        assertEquals(1, members.size)
        val winner = members.single()
        assertEquals(10L, winner.lifetimeTotalCount)
        assertEquals(base + 5_000L, winner.updatedAtMillis)
        assertEquals(base - 50_000L, winner.joinedAtMillis)
        assertEquals("Rza", winner.displayName)
        assertTrue("stamp-1" in winner.statsPushStamps)
        assertTrue("stamp-2" in winner.statsPushStamps)
        // Owner row survives the dedupe.
        assertEquals(listOf("a"), decoded.ownerUserIds)
    }

    // F2) Far past four duplicates the last/newest row
    // still wins, and a later distinct member keeps
    // first-occurrence order behind the merged row.
    @Test
    fun f2_manyDuplicatesNewestWinsOrderKept() {
        val base = 1_700_000_000_000L
        val rows = (0 until 200).map { i ->
            rowJson(
                "a",
                lifetime = if (i == 199) 7L else 900L,
                updatedAt = base + i * 1_000L
            )
        } + rowJson("b", 5L, base)
        val decoded = GroupRepository.decodeGroupFromBackup(
            groupJsonWithMembers(rows)
        )
        assertNotNull(decoded)
        assertEquals(
            listOf("a", "b"),
            decoded!!.members.map { it.userId }
        )
        assertEquals(7L, decoded.members[0].lifetimeTotalCount)
        assertEquals(
            base + 199_000L, decoded.members[0].updatedAtMillis
        )
    }

    // F2) Timestamp ties keep the strongest row, even
    // when it sits past the old cap; a later weaker
    // tie never replaces it.
    @Test
    fun f2_tieStrongestPastCapWins() {
        val base = 1_700_000_000_000L
        val decoded = GroupRepository.decodeGroupFromBackup(
            groupJsonWithMembers(
                listOf(
                    rowJson("a", 100L, base),
                    rowJson("a", 100L, base),
                    rowJson("a", 100L, base),
                    rowJson("a", 100L, base),
                    rowJson("a", 500L, base),
                    rowJson("a", 200L, base)
                )
            )
        )
        assertNotNull(decoded)
        assertEquals(
            500L, decoded!!.members.single().lifetimeTotalCount
        )
    }

    // Pill) Canvas bubble: spoken name bounded, window
    // size bounded, raw state name untouched.
    @Test
    fun pill_canvasNameBounded() {
        val state = FloatingBubbleUiState(
            isRunning = true,
            mode = FloatingTargetMode.GROUP,
            activeGroupId = "grp_r40b",
            activeGroupName = mega,
            activeGroupTotal = 42L
        )
        val view = OneCroreFloatingBubbleView(context)
        view.updateFromState(state)
        assertEquals(
            "$cappedMega floating button, total 42. " +
                "Tap to add 1 to $cappedMega",
            view.contentDescription?.toString()
        )
        val (widthPx, _) = view.desiredWindowSizePx(state)
        val density = context.resources.displayMetrics.density
        assertTrue(widthPx <= (140f * density).toInt() + 1)
        // Raw identity untouched.
        assertEquals(mega, state.activeGroupName)
    }

    // Pill) Compose bubble: label text, spoken
    // description and click-action label all bounded;
    // the raw manager state name stays whole.
    @Test
    fun pill_composeNameBounded() {
        TestAuthSeed.signIn()
        WidgetAndFloatingBridge.setActiveUserId(context, "a")
        FloatingCounterManager
            .setOverlayPermissionOverrideForTest(true)
        assertTrue(
            FloatingCounterManager.startGroupFloatingButton(
                context, group(name = mega)
            )
        )
        try {
            composeTestRule.setContent {
                OneCroreTheme {
                    FloatingCounterBubbleComposable()
                }
            }
            composeTestRule.waitForIdle()
            val bubble = composeTestRule
                .onNodeWithTag("floating_counter_button")
            val config = bubble.fetchSemanticsNode().config
            assertEquals(
                listOf(
                    "$cappedMega floating button total 5"
                ),
                config[SemanticsProperties.ContentDescription]
            )
            assertEquals(
                "Tap to add 1 to $cappedMega",
                config[SemanticsActions.OnClick].label
            )
            composeTestRule
                .onNodeWithTag("group_floating_pill_name")
                .assertExists()
            composeTestRule.onNodeWithText(cappedMega)
                .assertExists()
            assertTrue(
                composeTestRule.onAllNodesWithText(mega)
                    .fetchSemanticsNodes().isEmpty()
            )
            // Round 42 N5: stored pill name is the bounded
            // capped name, not the raw mega name.
            assertEquals(
                cappedMega,
                FloatingCounterManager.state.value.activeGroupName
            )
        } finally {
            FloatingCounterManager.resetForTest(context)
        }
    }

    // GroupsScreens) Detail header + member row: mega
    // group/member names bounded, mega member id
    // testTag bounded, raw group untouched.
    @Test
    fun groups_detailNamesAndTagsBounded() {
        val megaUid = "u".repeat(1_000)
        val corrupt = group(
            name = mega,
            members = listOf(
                member("a"),
                member(megaUid, lifetime = 5L, displayName = mega)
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
        // Header + member row both carry the bounded
        // name; the mega string itself never renders.
        assertTrue(
            composeTestRule.onAllNodesWithText(cappedMega)
                .fetchSemanticsNodes().size >= 2
        )
        assertTrue(
            composeTestRule.onAllNodesWithText(mega)
                .fetchSemanticsNodes().isEmpty()
        )
        composeTestRule.onNodeWithTag(
            "group_member_row_" + "u".repeat(39) + "\u2026"
        ).assertExists()
        // Raw identity untouched.
        assertEquals(mega, corrupt.name)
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
    }
}
