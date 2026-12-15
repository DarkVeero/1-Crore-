package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupType
import com.example.groups.InviteLink
import com.example.groups.MAX_CACHED_SANITIZED_DOCS
import com.example.groups.MAX_CACHED_SANITIZED_TOTAL_ENTRIES
import com.example.groups.MemberHistoryDoc
import com.example.groups.PendingInviteStore
import com.example.groups.boundedPendingCodeKey
import com.example.groups.cachedSanitizeGroupMemberDays
import com.example.groups.clearSanitizedDaysCache
import com.example.groups.freshPeriodHistories
import com.example.groups.isClipboardDismissalActive
import com.example.groups.periodDeferredNote
import com.example.groups.sanitizedDaysCacheRetainedEntries
import com.example.groups.sanitizedDaysCacheSize
import com.example.groups.shouldClearPendingInviteForAccount
import com.example.ui.screens.extractCopyableInviteLink
import com.example.ui.screens.inviteLinkChipLabel
import java.time.LocalDate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Round 43 Area B regression tests.
 * F1) Sanitize-once cache retention bounded by
 *     total entries + LRU eviction; only the
 *     immutable result is registered (no raw/copy).
 * F2) Entry-budget allocation by viewer + lifetime
 *     rank, truthful deferred note.
 * F3) Padded/lowercase stored pending code clears;
 *     lowercase dismissal entry matches.
 * F4) Copy chip names the invite link; khas pin:
 *     copy is the FULL link, exact code only.
 * Written, not run (per task instruction).
 */
@RunWith(RobolectricTestRunner::class)
class GroupRound43AreaBTest {

    private lateinit var context: Context
    private val today: LocalDate = LocalDate.of(2026, 12, 16)
    private val now: Long = 1_800_000_000_000L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(
            "pending_invite", Context.MODE_PRIVATE
        ).edit().clear().commit()
        clearSanitizedDaysCache()
    }

    @After
    fun tearDown() {
        context.getSharedPreferences(
            "pending_invite", Context.MODE_PRIVATE
        ).edit().clear().commit()
        clearSanitizedDaysCache()
    }

    private fun member(
        userId: String = "a",
        lifetime: Long = 0L,
        todayCount: Long = 0L,
        weeklyCount: Long = 0L
    ) = GroupMemberProgress(
        userId = userId,
        displayName = userId,
        todayCount = todayCount,
        todayDateKey = today.toString(),
        lifetimeTotalCount = lifetime,
        weeklyCount = weeklyCount,
        weeklyDateKey = GroupLogic.currentIsoWeekKey(today),
        updatedAtMillis = 100L,
        joinedAtMillis = 0L
    )

    private fun group(
        members: List<GroupMemberProgress>
    ) = GroupItem(
        id = "grp_r43b",
        name = "Halqa",
        inviteCode = "ABC234",
        type = GroupType.MAIN_DUROOD,
        creatorUserId = members.first().userId,
        ownerUserIds = listOf(members.first().userId),
        members = members,
        createdAtMillis = 0L,
        updatedAtMillis = 100L
    )

    /** [count] distinct canonical past days, 1 each. */
    private fun bigDays(count: Int): Map<String, Long> {
        val start = LocalDate.of(2010, 1, 1)
        return (0 until count).associate {
            start.plusDays(it.toLong()).toString() to 1L
        }
    }

    // ---- F1 cache retention ----

    @Test
    fun f1_cache_totalEntriesBoundedWithEviction() {
        val m = member(lifetime = 1_000_000L)
        // 100 max-shape docs x 4,000 days: the old
        // doc-count bound pinned all of them (x3
        // instances); total retained entries must now
        // stay inside the budget.
        repeat(100) {
            cachedSanitizeGroupMemberDays(bigDays(4_000), m, today)
        }
        assertTrue(
            sanitizedDaysCacheRetainedEntries() <=
                MAX_CACHED_SANITIZED_TOTAL_ENTRIES
        )
        assertTrue(sanitizedDaysCacheSize() < 100)
        assertTrue(
            sanitizedDaysCacheSize() <= MAX_CACHED_SANITIZED_DOCS
        )
    }

    @Test
    fun f1_cache_lruKeepsTouchedEvictsEldest() {
        val m = member(lifetime = 1_000_000L)
        val results = (0 until 65).map {
            cachedSanitizeGroupMemberDays(bigDays(4_000), m, today)
        }
        // Touch the eldest: it becomes most-recent.
        assertSame(
            results[0],
            cachedSanitizeGroupMemberDays(results[0], m, today)
        )
        // One more registration busts the budget and
        // evicts the now-eldest (results[1]), not the
        // touched results[0].
        cachedSanitizeGroupMemberDays(bigDays(4_000), m, today)
        assertSame(
            results[0],
            cachedSanitizeGroupMemberDays(results[0], m, today)
        )
        assertNotSame(
            results[1],
            cachedSanitizeGroupMemberDays(results[1], m, today)
        )
    }

    @Test
    fun f1_cache_onlyResultRegistered_noStaleRaw() {
        val m = member(
            lifetime = 1_000L, weeklyCount = 1_000L
        )
        val raw = mutableMapOf("2026-12-15" to 5L)
        val first = cachedSanitizeGroupMemberDays(raw, m, today)
        // One registration only — raw and copy are not
        // registered alongside the result.
        assertEquals(1, sanitizedDaysCacheSize())
        // Sanitize-once: the held result instance hits
        // and returns itself, registering nothing new.
        val retained = sanitizedDaysCacheRetainedEntries()
        assertSame(
            first,
            cachedSanitizeGroupMemberDays(first, m, today)
        )
        assertEquals(1, sanitizedDaysCacheSize())
        assertEquals(
            retained, sanitizedDaysCacheRetainedEntries()
        )
        // A mutated raw map never stale-hits: it is
        // not a key, so the fresh content sanitizes.
        raw["2026-12-15"] = 999L
        assertEquals(
            999L,
            cachedSanitizeGroupMemberDays(raw, m, today)[
                "2026-12-15"
            ]
        )
    }

    @Test
    fun f1_cache_emptyDocsBoundedByDocCap() {
        val m = member(lifetime = 1_000L)
        repeat(2_000) {
            cachedSanitizeGroupMemberDays(
                HashMap(), m, today
            )
        }
        assertTrue(
            sanitizedDaysCacheSize() <= MAX_CACHED_SANITIZED_DOCS
        )
        assertTrue(
            sanitizedDaysCacheRetainedEntries() <=
                MAX_CACHED_SANITIZED_TOTAL_ENTRIES
        )
    }

    // ---- F2 budget allocation + note ----

    @Test
    fun f2_budget_viewerAndTopLifetimeFundedFirst() {
        // Roster join order: early joiner with a
        // budget-eating doc first, viewer and the
        // highest-lifetime member last. Join order
        // deferred both; rank order funds both.
        val early = member("early", lifetime = 10L)
        val viewer = member("viewer", lifetime = 20L)
        val top = member("top", lifetime = 999_999L)
        val garbage = (0 until 262_144).associate {
            "k$it" to 1L
        }
        val histories = mapOf(
            "early" to MemberHistoryDoc(
                userId = "early", days = garbage
            ),
            "viewer" to MemberHistoryDoc(
                userId = "viewer",
                days = mapOf("2026-12-15" to 3L)
            ),
            "top" to MemberHistoryDoc(
                userId = "top",
                days = mapOf("2026-12-15" to 7L)
            )
        )
        val judged = freshPeriodHistories(
            histories,
            group(listOf(early, viewer, top)),
            "viewer",
            today
        )!!
        assertTrue("viewer" in judged)
        assertTrue("top" in judged)
        assertFalse("early" in judged)
        // Result order stays roster order.
        assertEquals(
            listOf("viewer", "top"), judged.keys.toList()
        )
    }

    @Test
    fun f2_budget_lifetimeRankAmongNonViewers() {
        val viewer = member("viewer", lifetime = 1L)
        val low = member("low", lifetime = 100L)
        val high = member("high", lifetime = 200L)
        val big = (0 until 200_000).associate { "k$it" to 1L }
        val histories = mapOf(
            "low" to MemberHistoryDoc(userId = "low", days = big),
            "high" to MemberHistoryDoc(
                userId = "high", days = big
            )
        )
        val judged = freshPeriodHistories(
            histories,
            group(listOf(low, high, viewer)),
            "viewer",
            today
        )!!
        // Only one 200k doc fits; the higher lifetime
        // (later in roster order) is funded.
        assertTrue("high" in judged)
        assertFalse("low" in judged)
    }

    @Test
    fun f2_fullyFunded_byteStable() {
        val a = member(
            "a", lifetime = 1_000L, weeklyCount = 1_000L
        )
        val b = member(
            "b", lifetime = 1_000L, weeklyCount = 1_000L
        )
        val histories = mapOf(
            "a" to MemberHistoryDoc(
                userId = "a",
                days = mapOf("2026-12-15" to 5L)
            ),
            "b" to MemberHistoryDoc(
                userId = "b",
                days = mapOf("2026-12-14" to 2L)
            )
        )
        val judged = freshPeriodHistories(
            histories, group(listOf(a, b)), "a", today
        )!!
        assertEquals(listOf("a", "b"), judged.keys.toList())
        assertEquals(
            mapOf("2026-12-15" to 5L),
            judged.getValue("a").days
        )
        assertEquals(
            mapOf("2026-12-14" to 2L),
            judged.getValue("b").days
        )
    }

    @Test
    fun f2_deferredNote_truthful() {
        assertNull(periodDeferredNote(0))
        assertNull(periodDeferredNote(-2))
        assertEquals(
            "Period counts may be incomplete: " +
                "1 member is not loaded yet.",
            periodDeferredNote(1)
        )
        assertEquals(
            "Period counts may be incomplete: " +
                "7 members are not loaded yet.",
            periodDeferredNote(7)
        )
        assertFalse(periodDeferredNote(7)!!.contains("top"))
    }

    // ---- F3 pending clear / dismissal ----

    @Test
    fun f3_clear_paddedLowercaseStoredClears() {
        assertTrue(
            shouldClearPendingInviteForAccount(
                " abc234 ", "ABC234", "a", "a"
            )
        )
        assertTrue(
            shouldClearPendingInviteForAccount(
                "abc234", " abc234 ", "a", "a"
            )
        )
        assertTrue(
            shouldClearPendingInviteForAccount(
                "AbC234", "aBc234", "", "b"
            )
        )
        // Still exact about WHICH code and WHOSE slot.
        assertFalse(
            shouldClearPendingInviteForAccount(
                " abc234 ", "XYZ999", "a", "a"
            )
        )
        assertFalse(
            shouldClearPendingInviteForAccount(
                " abc234 ", "ABC234", "a", "b"
            )
        )
        // Punctuated / mega / manufactured forms are
        // no key and never match.
        assertFalse(
            shouldClearPendingInviteForAccount(
                "ABC-234", "ABC234", "a", "a"
            )
        )
        assertFalse(
            shouldClearPendingInviteForAccount(
                " ".repeat(100_000) + "abc234",
                "ABC234", "a", "a"
            )
        )
        assertNull(boundedPendingCodeKey("ABC2ß"))
        assertEquals("ABC234", boundedPendingCodeKey(" abc234 "))
    }

    @Test
    fun f3_store_paddedStoredCodePeeksAndClears() {
        val prefs = context.getSharedPreferences(
            "pending_invite", Context.MODE_PRIVATE
        )
        prefs.edit()
            .putString("pending_code", " abc234 ")
            .putLong("pending_saved_at_millis", now)
            .putString("pending_bound_user_id", "a")
            .commit()
        // Peek accepts the padded/lowercase stored
        // code (join succeeds on it) and returns it
        // canonical (Round 44 audit — verbatim return
        // mismatched exact caller compares)...
        assertEquals(
            "ABC234",
            PendingInviteStore.peek(context, "a", now + 1)
        )
        // ...and the post-join clear now removes it,
        // instead of re-joining every cold start.
        PendingInviteStore.clear(context, "ABC234", "a")
        assertNull(PendingInviteStore.peek(context, "a", now + 2))
    }

    @Test
    fun f3_dismissal_lowercaseEntryMatches() {
        val entries = setOf("abc234|userA|${now - 1_000}")
        assertTrue(
            isClipboardDismissalActive(
                entries, "ABC234", "userA", now
            )
        )
        val padded = setOf(" abc234 | userA |${now - 1_000}")
        assertTrue(
            isClipboardDismissalActive(
                padded, "ABC234", "userA", now
            )
        )
        // Per-account and expiry rules unchanged.
        assertFalse(
            isClipboardDismissalActive(
                entries, "ABC234", "userB", now
            )
        )
        assertFalse(
            isClipboardDismissalActive(
                setOf("abc234|userA|${now - 8L * 24 * 3600 * 1000}"),
                "ABC234", "userA", now
            )
        )
        // Prune dedupes case variants to the newest.
        val pruned = PendingInviteStore
            .prunedClipboardDismissals(
                setOf(
                    "ABC234|userA|${now - 2_000}",
                    "abc234|userA|${now - 1_000}"
                ),
                now
            )
        assertEquals(1, pruned.size)
        // Round 44 audit: retained entry re-encoded
        // canonical, not carried verbatim.
        assertTrue(pruned.single().startsWith("ABC234|"))
    }

    // ---- F4 chip label + khas full-link copy ----

    @Test
    fun f4_chipLabel_namesInviteLinkCodeVisible() {
        assertEquals(
            "Invite link · ABC234",
            inviteLinkChipLabel("ABC234")
        )
    }

    @Test
    fun khas_copyIsFullLinkExactCodeOnly() {
        // Copy tap = POORA link, proven-published
        // exact code only; zero code-only paths.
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
    }
}
