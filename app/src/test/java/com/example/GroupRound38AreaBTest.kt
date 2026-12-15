package com.example

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import com.example.data.BackupCodec
import com.example.groups.GroupCelebrationStore
import com.example.groups.GroupItem
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.groups.InviteLink
import com.example.groups.PendingInviteStore
import com.example.notifications.top3FetchOrder
import com.example.notifications.top3FreshRanking
import com.example.notifications.top3WeekRankingProven
import com.example.ui.screens.extractCopyableInviteLink
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import java.time.LocalDate
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Round 38 Area B regression tests.
 * F1) decodeGroupJson opt* coercion invented values.
 * F2) history-reduce prune deleted parsed-valid
 *     markers; duplicates resolved by set order.
 * F3) preserved corrupt history days unbounded by
 *     size, future corrupt carried, out-of-range
 *     integral erased, early-return marker clear.
 * F4) week snapshot shape; future seen stamps.
 * F5) unbounded corrupt scans / eager large-group
 *     work (ledger, owner intent, kept notices,
 *     clipboard, Top 3 fetch).
 * Plus the khas copy-link pin.
 * Written, not run (per task instruction).
 */
@RunWith(RobolectricTestRunner::class)
class GroupRound38AreaBTest {

    private lateinit var context: Context

    private val groupPrefs: SharedPreferences
        get() = context.getSharedPreferences(
            "one_crore_groups_store_prefs", Context.MODE_PRIVATE
        )
    private val celebrationPrefs: SharedPreferences
        get() = context.getSharedPreferences(
            "one_crore_group_celebration_prefs",
            Context.MODE_PRIVATE
        )
    private val invitePrefs: SharedPreferences
        get() = context.getSharedPreferences(
            "pending_invite", Context.MODE_PRIVATE
        )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        if (FirebaseApp.getApps(context).isEmpty()) {
            FirebaseApp.initializeApp(context)
        }
        FirebaseAuth.getInstance().signOut()
        GroupRepository.resetForTest(context)
        GroupCelebrationStore.resetForTest(context)
        invitePrefs.edit().clear().commit()
    }

    @After
    fun tearDown() {
        GroupRepository.resetForTest(context)
        GroupCelebrationStore.resetForTest(context)
        invitePrefs.edit().clear().commit()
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

    private fun groupJson(): JSONObject {
        val group = GroupItem(
            id = "grp_r38b",
            name = "Halqa",
            inviteCode = "ABC234",
            type = GroupType.MAIN_DUROOD,
            creatorUserId = "a",
            ownerUserIds = listOf("a"),
            members = listOf(member("a"), member("b")),
            serverTotalCount = 10L,
            createdAtMillis = 1_700_000_000_000L,
            updatedAtMillis = 100L,
            weeklyTargetCount = 500L
        )
        return JSONObject(
            GroupRepository.encodeGroupForBackup(group).toString()
        )
    }

    // F1) Fractional / string numbers never truncate or
    // coerce into counts, targets or stamps.
    @Test
    fun decode_fractionalAndStringNumbersReadAbsent() {
        val obj = groupJson()
        obj.put("targetCount", 123.5)
        obj.put("weeklyTargetCount", "500")
        obj.put("serverTotalCount", 1.9)
        obj.put("createdAtMillis", "1700000000000")
        val row = obj.getJSONArray("members").getJSONObject(0)
        row.put("todayCount", 1.9)
        row.put("lifetimeTotalCount", "999")
        row.put("weeklyCount", 2.5)
        row.put("updatedAtMillis", 123.5)
        row.put("statsRowSynthesized", "true")
        val decoded = GroupRepository.decodeGroupFromBackup(obj)
        assertEquals(
            com.example.data.DuroodRepository.ONE_CRORE,
            decoded?.targetCount
        )
        assertNull(decoded?.weeklyTargetCount)
        assertNull(decoded?.serverTotalCount)
        assertEquals(0L, decoded?.createdAtMillis)
        val a = decoded?.members?.first { it.userId == "a" }
        assertEquals(0L, a?.todayCount)
        assertEquals(0L, a?.lifetimeTotalCount)
        assertEquals(0L, a?.weeklyCount)
        assertEquals(0L, a?.updatedAtMillis)
        assertFalse(a?.statsRowSynthesized ?: true)
    }

    // F1) Numeric/boolean ids, names and invite code
    // never become valid-looking strings.
    @Test
    fun decode_nonStringIdsNamesInviteRejected() {
        assertNull(
            GroupRepository.decodeGroupFromBackup(
                groupJson().put("inviteCode", 123456)
            )
        )
        assertNull(
            GroupRepository.decodeGroupFromBackup(
                groupJson().put("id", 123456)
            )
        )
        assertNull(
            GroupRepository.decodeGroupFromBackup(
                groupJson().put("name", 42)
            )
        )
        val obj = groupJson()
        obj.getJSONArray("members").getJSONObject(1)
            .put("userId", 222)
        obj.getJSONArray("members").getJSONObject(0)
            .put("displayName", true)
        obj.put("creatorUserId", 111)
        obj.put("ownerUserIds", JSONArray(listOf(111, "a")))
        obj.put(
            "removedUserIds",
            JSONArray(listOf(333, "removed1", "a"))
        )
        val decoded = GroupRepository.decodeGroupFromBackup(obj)
        assertEquals(
            listOf("a"), decoded?.members?.map { it.userId }
        )
        assertEquals("Friend", decoded?.members?.first()?.displayName)
        assertEquals("", decoded?.creatorUserId)
        assertEquals(listOf("a"), decoded?.ownerUserIds)
        // Member "a" is never removed; numeric id drops.
        assertEquals(listOf("removed1"), decoded?.removedUserIds)
    }

    // F1 audit) BackupCodec numeric counter id/name and
    // group id are dropped, not coerced.
    @Test
    fun backupCodec_numericIdsDropped() {
        val payload = BackupCodec.decode(
            """
            {"app":"1 Crore","version":1,
             "customCounters":[{"id":123,"name":"X",
               "targetCount":10,"currentCount":1},
              {"id":"c1","name":42,
               "targetCount":10,"currentCount":1}],
             "groups":[{"id":123456}]}
            """.trimIndent()
        )
        assertTrue(payload.customCounters.isEmpty())
        assertEquals(2, payload.droppedCounters)
        assertTrue(payload.groups.isEmpty())
        assertEquals(1, payload.droppedGroups)
    }

    // F2) Parsed-valid non-canonical markers are not
    // malformed; prune canonicalizes + dedupes to the
    // minimum target instead of deleting.
    @Test
    fun reduceMarkers_canonicalizedNotDeleted() {
        val key = "pending_history_reduce_ids"
        for (entry in listOf(
            "g1|u1|2025-01-01|05",
            "g1|u1|2025-01-01|+5",
            "g1|u1|2025-01-01|-5"
        )) {
            assertFalse(
                GroupRepository.isMalformedPendingEntry(key, entry)
            )
        }
        assertTrue(
            GroupRepository.isMalformedPendingEntry(
                key, "g1|u1|2025-01-01|five"
            )
        )
        val canonical =
            GroupRepository.canonicalizePendingHistoryReduceEntries(
                setOf(
                    "g1|u1|2025-01-01|05",
                    "g1|u1|2025-01-01|3",
                    "g1|u1|2025-01-02|-5",
                    "g1|u1|bad|5",
                    "g1|u2|2025-01-01|7"
                )
            )
        assertEquals(
            setOf(
                "g1|u1|2025-01-01|3",
                "g1|u1|2025-01-02|0",
                "g1|u2|2025-01-01|7"
            ),
            canonical
        )
        // Prune keeps the reduction (canonical, one entry).
        groupPrefs.edit().putStringSet(
            key,
            setOf("g1|u1|2025-01-01|05", "g1|u1|2025-01-01|3")
        ).commit()
        GroupRepository.pruneMalformedPendingEntries(context)
        assertEquals(
            setOf("g1|u1|2025-01-01|3"),
            groupPrefs.getStringSet(key, emptySet())
        )
        // Reader resolves duplicates deterministically (min).
        groupPrefs.edit().putStringSet(
            key,
            setOf("g1|u1|2025-01-01|9", "g1|u1|2025-01-01|4")
        ).commit()
        assertEquals(
            mapOf("2025-01-01" to 4L),
            GroupRepository.readPendingHistoryReduceDays(
                context, "g1", "u1"
            )
        )
    }

    // F3) Size bounds, future exclusion, out-of-range
    // integral preservation.
    @Test
    fun corruptHistoryDays_sizeFutureOutOfRange() {
        val today = LocalDate.of(2026, 12, 16)
        val raw = mapOf<String, Any>(
            "2026-12-15" to "x".repeat(10_000),
            "2026-12-14" to 1.9,
            "2026-12-13" to -5L,
            "2026-12-12" to 200_000_000L,
            "2026-12-11" to 50L,
            "2026-12-17" to "future-corrupt",
            "2026-12-18" to 60L
        )
        val (carried, notCarried) =
            GroupRepository.corruptHistoryDaysSplit(
                existingRawDays = raw,
                computedDateKeys = emptySet(),
                excludedDateKeys = emptySet(),
                maxPreserved = 100,
                today = today
            )
        assertEquals(
            setOf("2026-12-14", "2026-12-13", "2026-12-12"),
            carried.keys
        )
        // Oversized is not carried (aside-preserved by
        // the caller); future corrupt is excluded
        // entirely, like future integral days.
        assertEquals(setOf("2026-12-15"), notCarried.keys)
        // Total bound: many medium values stop at the cap.
        val many = (0 until 100).associate { i ->
            LocalDate.of(2026, 1, 1).plusDays(i.toLong())
                .toString() to "y".repeat(2_000)
        }
        val (carriedMany, notCarriedMany) =
            GroupRepository.corruptHistoryDaysSplit(
                existingRawDays = many,
                computedDateKeys = emptySet(),
                excludedDateKeys = emptySet(),
                maxPreserved = 100,
                today = today
            )
        assertTrue(carriedMany.isNotEmpty())
        assertTrue(notCarriedMany.isNotEmpty())
        assertEquals(100, carriedMany.size + notCarriedMany.size)
        // Nested huge value estimates oversized without
        // walking it all.
        val nested = mapOf<String, Any>(
            "2026-12-10" to mapOf("a" to listOf("z".repeat(50_000)))
        )
        assertTrue(
            GroupRepository.corruptHistoryDaysNotCarried(
                nested, emptySet(), emptySet(), 10, today
            ).containsKey("2026-12-10")
        )
    }

    // F4) Week snapshot strict shape.
    @Test
    fun weekSnapshot_strictShape() {
        fun put(raw: String) {
            celebrationPrefs.edit()
                .putString("week_snapshot_u1_g1", raw).commit()
        }
        put("2026-W51|500|1700000000000")
        assertEquals(
            Triple("2026-W51", 500L, 1_700_000_000_000L),
            GroupCelebrationStore.readWeekSnapshot(
                context, "u1", "g1"
            )
        )
        put("2026-W51|500")
        assertEquals(
            Triple("2026-W51", 500L, 0L),
            GroupCelebrationStore.readWeekSnapshot(
                context, "u1", "g1"
            )
        )
        for (bad in listOf(
            "2020-W99|999999999|1700000000000",
            "2026-W51|99999999999999999|1700000000000",
            "2026-W51|05|1700000000000",
            "2026-W51|+5|1700000000000",
            "2026-W51|-5|1700000000000",
            "2026-W51|500|1700000000000|extra",
            "2026-W51|500|notanumber",
            "2026-W51|500|-1",
            "garbage|500|1700000000000",
            "2026-W51"
        )) {
            put(bad)
            assertNull(
                bad,
                GroupCelebrationStore.readWeekSnapshot(
                    context, "u1", "g1"
                )
            )
        }
    }

    // F4) Future seen stamps clamp and cannot crowd
    // genuinely recent ids out of the cap.
    @Test
    fun pruneSeenIds_futureStampsClamped() {
        val now = 1_700_000_000_000L
        val ids = mutableSetOf<String>()
        // 400 future-stamped corrupt entries.
        for (i in 0 until 400) {
            ids += "future-$i|${now + 86_400_000L * 365}"
        }
        // 200 genuinely recent entries.
        for (i in 0 until 200) {
            ids += "recent-$i|${now - i * 1_000L}"
        }
        val pruned = GroupCelebrationStore.pruneSeenIds(
            ids, "recent-0", nowMillis = now
        )
        assertEquals(500, pruned.size)
        // No future stamp survives the prune.
        assertTrue(
            pruned.none {
                GroupCelebrationStore.seenStampOf(it) > now
            }
        )
        // The most recent real ids survive.
        val keptIds = pruned.map {
            GroupCelebrationStore.seenIdOf(it)
        }.toSet()
        assertTrue("recent-1" in keptIds)
        assertTrue("recent-50" in keptIds)
    }

    // F5) Ledger corrupt repr is size-bounded.
    @Test
    fun ledgerCorruptRepr_bounded() {
        val huge = GroupRepository.boundedLedgerCorruptRepr(
            "x".repeat(100_000)
        )
        assertTrue(huge.length < 300)
        assertTrue(huge.contains("len=100000"))
        assertEquals(
            "<object keys=2>",
            GroupRepository.boundedLedgerCorruptRepr(
                JSONObject().put("a", 1).put("b", 2)
            )
        )
        assertEquals(
            "corrupt",
            GroupRepository.boundedLedgerCorruptRepr("corrupt")
        )
    }

    // F5) Owner intent raw/entry/shape bounds.
    @Test
    fun ownerIntent_boundedParse() {
        assertEquals(
            listOf("a") to listOf("a", "b"),
            GroupRepository.parsePendingOwnerIntent("a>a,b")
        )
        // Duplicates collapse.
        assertEquals(
            listOf("a") to listOf("a", "b"),
            GroupRepository.parsePendingOwnerIntent("a,a>a,b,b")
        )
        assertNull(
            GroupRepository.parsePendingOwnerIntent(
                "a>" + "x".repeat(5_000)
            )
        )
        assertNull(
            GroupRepository.parsePendingOwnerIntent("a>bad|id")
        )
        assertNull(
            GroupRepository.parsePendingOwnerIntent(
                "a>" + (1..30).joinToString(",") { "u$it" }
            )
        )
        assertNull(
            GroupRepository.parsePendingOwnerIntent("no-separator")
        )
    }

    // F5) Kept notices: legacy survives a different
    // code's notice for the same owner; duplicates and
    // corrupt bulk are capped.
    @Test
    fun keptNotices_legacyAndBounds() {
        val now = System.currentTimeMillis()
        invitePrefs.edit()
            .putStringSet(
                "kept_notice_entries",
                setOf("AAA234|userA|$now")
            )
            .putString("kept_notice_code", "BBB234")
            .putString("kept_notice_user_id", "userA")
            .putLong("kept_notice_at_millis", now - 1_000L)
            .commit()
        // Newest first: the set notice, then the legacy
        // one — neither dropped.
        assertEquals(
            "AAA234",
            PendingInviteStore.consumeKeptInviteNotice(
                context, "userA", now
            )
        )
        assertEquals(
            "BBB234",
            PendingInviteStore.consumeKeptInviteNotice(
                context, "userA", now
            )
        )
        assertNull(
            PendingInviteStore.consumeKeptInviteNotice(
                context, "userA", now
            )
        )
        // Corrupt bulk: 300 entries for one owner cap
        // to the per-owner bound on the next write.
        val bulk = (0 until 300).map { i ->
            val code = "A" + i.toString().padStart(5, '0')
            "$code|userB|${now - i}"
        }.toSet()
        invitePrefs.edit()
            .putStringSet("kept_notice_entries", bulk)
            .commit()
        PendingInviteStore.consumeKeptInviteNotice(
            context, "userB", now
        )
        val remaining = invitePrefs.getStringSet(
            "kept_notice_entries", emptySet()
        ).orEmpty()
        assertTrue(remaining.size <= 4)
    }

    // F5) Clipboard exact shapes bounded by length.
    @Test
    fun clipboard_lengthBounded() {
        assertEquals(
            "ABC234",
            InviteLink.extractCodeFromClipboardText(
                "https://gen-lang-client-0318050933" +
                    ".firebaseapp.com/join/ABC234"
            )
        )
        assertEquals(
            "ABC234",
            InviteLink.extractCodeFromClipboardText("ABC234")
        )
        assertNull(
            InviteLink.extractCodeFromClipboardText(
                " ".repeat(10_000) + "ABC234"
            )
        )
        assertNull(
            InviteLink.extractCodeFromClipboardText(
                "x".repeat(10_000)
            )
        )
    }

    // F5) Top 3 fetch order + proof + fresh ranking
    // with a proven-unfetched member.
    @Test
    fun top3_boundedFetchProof() {
        val weekStart = LocalDate.of(2026, 12, 7)
        val weekEnd = weekStart.plusDays(6)
        val members = listOf(
            member("self", lifetime = 0L),
            member("big", lifetime = 10_000L),
            member("mid", lifetime = 500L),
            member("zero", lifetime = 0L)
        )
        val order = top3FetchOrder(members, "self", weekEnd)
        // Self first, then bound order; zero-bound
        // non-self is never fetched.
        assertEquals(
            listOf("self", "big", "mid"),
            order.map { it.userId }
        )
        assertTrue(top3WeekRankingProven(listOf(100, 90, 80), 79))
        assertFalse(top3WeekRankingProven(listOf(100, 90, 80), 80))
        assertFalse(top3WeekRankingProven(listOf(100, 90), 1))
        assertTrue(top3WeekRankingProven(listOf(100), 0))
        assertTrue(top3WeekRankingProven(emptyList(), 0))
        // Fresh ranking: unfetched member with a bound
        // below third place cannot change the list;
        // at/above it the ranking is unprovable.
        fun row(uid: String, lifetime: Long) =
            member(uid, lifetime = lifetime)
        val fetched = mapOf(
            "a" to (0L to mapOf(weekStart.toString() to 100L)),
            "b" to (0L to mapOf(weekStart.toString() to 90L)),
            "c" to (0L to mapOf(weekStart.toString() to 80L))
        )
        val freshProven = listOf(
            row("a", 100L), row("b", 90L), row("c", 80L),
            row("d", 79L)
        )
        assertEquals(
            listOf("a", "b", "c"),
            top3FreshRanking(
                freshProven, fetched, 0L, weekStart, weekEnd
            )?.map { it.first }
        )
        val freshUnproven = listOf(
            row("a", 100L), row("b", 90L), row("c", 80L),
            row("d", 80L)
        )
        assertNull(
            top3FreshRanking(
                freshUnproven, fetched, 0L, weekStart, weekEnd
            )
        )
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
