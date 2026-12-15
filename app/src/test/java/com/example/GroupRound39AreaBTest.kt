package com.example

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import com.example.groups.GroupCelebrationStore
import com.example.groups.GroupItem
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.groups.InviteLink
import com.example.groups.PendingInviteStore
import com.example.groups.PeriodTargetProof
import com.example.groups.periodHistoryFetchPlan
import com.example.groups.periodTargetProof
import com.example.ui.screens.extractCopyableInviteLink
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import java.time.LocalDate
import java.time.ZoneId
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
 * Round 39 Area B regression tests.
 * N1) scan-cap crowding (removed/owners/memberIds/
 *     ledger/kept notices): dedupe/filter during the
 *     scan, cap counts distinct valid kept.
 * N2) rules extra-key poison — firestore.test.js.
 * N3) bounded period-history fetch plan + proof.
 * N4) corrupt owner intent != legacy absent.
 * N5) unbounded corrupt sets/registry caps + prune.
 * N6) clipboard text-backed bound only.
 * N7) week snapshot freshness upper bound.
 * Plus the khas copy-link pin.
 * Written, not run (per task instruction).
 */
@RunWith(RobolectricTestRunner::class)
class GroupRound39AreaBTest {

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
        lifetime: Long = 0L
    ) = GroupMemberProgress(
        userId = userId,
        displayName = userId,
        todayCount = 0L,
        todayDateKey = "",
        lifetimeTotalCount = lifetime,
        updatedAtMillis = 100L
    )

    private fun groupJson(): JSONObject {
        val group = GroupItem(
            id = "grp_r39b",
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

    private fun cloudRow(uid: String, lifetime: Long = 0L) =
        mapOf<String, Any?>(
            "userId" to uid,
            "displayName" to uid,
            "todayCount" to 0L,
            "todayDateKey" to "",
            "lifetimeTotalCount" to lifetime,
            "weeklyCount" to 0L,
            "weeklyDateKey" to "",
            "updatedAtMillis" to 100L
        )

    private fun cloudGroup(
        overrides: Map<String, Any?> = emptyMap()
    ): Map<String, Any?> = mapOf(
        "id" to "grp_r39b",
        "name" to "Halqa",
        "inviteCode" to "ABC234",
        "type" to "main_durood",
        "zikrName" to "",
        "targetCount" to 10_000_000L,
        "creatorUserId" to "a",
        "ownerUserIds" to listOf("a"),
        "memberIds" to listOf("a", "b"),
        "members" to listOf(cloudRow("a"), cloudRow("b")),
        "serverTotalCount" to 0L,
        "createdAtMillis" to 1000L,
        "updatedAtMillis" to 1000L
    ) + overrides

    // N1) Local removed list: 1,500 copies of one
    // revocation must not crowd distinct older ones.
    @Test
    fun removedDuplicates_doNotCrowdDistinct() {
        val obj = groupJson()
        val removed = JSONArray()
        removed.put("old1")
        removed.put("old2")
        repeat(1_500) { removed.put("dup1") }
        obj.put("removedUserIds", removed)
        val decoded = GroupRepository.decodeGroupFromBackup(obj)
        assertEquals(
            listOf("old1", "old2", "dup1"),
            decoded?.removedUserIds
        )
        // Cloud twin: newest-distinct scan.
        val cloud = GroupRepository.parseFirestoreGroupDocForTest(
            "grp_r39b",
            cloudGroup(
                mapOf(
                    "removedUserIds" to
                        listOf("old1", "old2") +
                        List(1_500) { "dup1" }
                )
            )
        )
        assertEquals(
            listOf("old1", "old2", "dup1"),
            cloud?.removedUserIds
        )
    }

    // N1) Owners: 2,000 ghosts before the real owner.
    @Test
    fun ghostOwners_doNotCrowdRealOwner() {
        val ghosts = (0 until 2_000).map { "ghost$it" }
        val cloud = GroupRepository.parseFirestoreGroupDocForTest(
            "grp_r39b",
            cloudGroup(
                mapOf("ownerUserIds" to ghosts + listOf("a", "b"))
            )
        )
        assertEquals(listOf("a", "b"), cloud?.ownerUserIds)
        // Local twin.
        val obj = groupJson()
        obj.put(
            "ownerUserIds",
            JSONArray(ghosts + listOf("b"))
        )
        assertEquals(
            listOf("b"),
            GroupRepository.decodeGroupFromBackup(obj)
                ?.ownerUserIds
        )
    }

    // N1 sibling) memberIds: invalid/duplicate flood
    // before the real members.
    @Test
    fun memberIdsFlood_doesNotCrowdMembers() {
        val flood = List(12_000) { "bad|id" } +
            List(12_000) { "a" }
        val cloud = GroupRepository.parseFirestoreGroupDocForTest(
            "grp_r39b",
            cloudGroup(
                mapOf("memberIds" to flood + listOf("b"))
            )
        )
        assertEquals(
            listOf("a", "b"),
            cloud?.members?.map { it.userId }
        )
    }

    // N1) Ledger: thousands of empty buckets before
    // the real user's bucket.
    @Test
    fun ledgerEmptyBuckets_doNotCrowdRealUser() {
        val root = JSONObject()
        for (i in 0 until 5_000) {
            root.put("empty$i", JSONObject())
        }
        root.put(
            "real",
            JSONObject().put(
                "g1",
                JSONObject().put("2026-12-01", 5)
            )
        )
        groupPrefs.edit()
            .putString("group_daily_ledger_json", root.toString())
            .commit()
        assertEquals(
            mapOf("g1" to mapOf("2026-12-01" to 5L)),
            GroupRepository.getGroupDailyLedgerSnapshot(
                context, "real"
            )
        )
    }

    // N1) Kept notices: invalid flood before a live
    // notice; the live one survives the write.
    @Test
    fun keptNoticeFlood_doesNotCrowdLive() {
        val now = System.currentTimeMillis()
        val entries = (0 until 600).map { "garbage-$it" }
            .toMutableSet()
        entries += "ABC234|userA|$now"
        invitePrefs.edit()
            .putStringSet("kept_notice_entries", entries)
            .commit()
        assertEquals(
            "ABC234",
            PendingInviteStore.consumeKeptInviteNotice(
                context, "userA", now
            )
        )
    }

    // N3) Fetch plan cap + proven zero + proof.
    @Test
    fun periodFetchPlan_boundedAndProof() {
        val periodEnd = LocalDate.of(2026, 12, 31)
        val members = mutableListOf(member("self", 999_999L))
        for (i in 0 until 600) {
            members += member("u$i", (600 - i).toLong())
        }
        members += member("zero", 0L)
        val plan = periodHistoryFetchPlan(
            members, "self", periodEnd
        )
        assertEquals(512, plan.fetchMembers.size)
        assertEquals(88, plan.deferredMembers.size)
        assertEquals(
            listOf("zero"),
            plan.provenZeroMembers.map { it.userId }
        )
        // Ranking order: highest lifetime first.
        assertEquals("u0", plan.fetchMembers.first().userId)
        assertTrue(plan.deferredUpperBound(periodEnd) > 0L)

        assertEquals(
            PeriodTargetProof.COMPLETE,
            periodTargetProof(500L, 10_000L, 500L)
        )
        assertEquals(
            PeriodTargetProof.NOT_COMPLETE,
            periodTargetProof(100L, 399L, 500L)
        )
        assertEquals(
            PeriodTargetProof.DEFERRED,
            periodTargetProof(100L, 400L, 500L)
        )
        assertEquals(
            PeriodTargetProof.NOT_COMPLETE,
            periodTargetProof(0L, 0L, 0L)
        )
    }

    // N4) Corrupt intent is not legacy absent.
    @Test
    fun ownerIntent_corruptDistinguishedFromAbsent() {
        val absent = GroupRepository.classifyPendingOwnerIntent(
            raw = null, present = false
        )
        assertEquals(
            GroupRepository.PendingOwnerIntentState.Absent,
            absent
        )
        for (bad in listOf(
            "garbage", "", "a>bad|id",
            "x".repeat(5_000)
        )) {
            assertEquals(
                bad,
                GroupRepository.PendingOwnerIntentState.Corrupt,
                GroupRepository.classifyPendingOwnerIntent(
                    raw = bad, present = true
                )
            )
        }
        // Present but unreadable (corrupt-typed) too.
        assertEquals(
            GroupRepository.PendingOwnerIntentState.Corrupt,
            GroupRepository.classifyPendingOwnerIntent(
                raw = null, present = true
            )
        )
        val valid = GroupRepository.classifyPendingOwnerIntent(
            raw = "a>a,b", present = true
        )
        assertTrue(
            valid is
                GroupRepository.PendingOwnerIntentState.Valid
        )
    }

    // N5) Seen set prunes on read and on markSeen
    // early-return.
    @Test
    fun seenSet_prunedOnReadAndMark() {
        val now = System.currentTimeMillis()
        val bulk = (0 until 600).map { "id-$it|${now - it}" }
            .toMutableSet()
        bulk += "keep-me|$now"
        celebrationPrefs.edit()
            .putStringSet("seen_celebrations_u1", bulk)
            .commit()
        val seen = GroupCelebrationStore.getSeenIds(context, "u1")
        assertTrue(seen.size <= 500)
        assertTrue("keep-me" in seen)
        val storedAfterRead = celebrationPrefs
            .getStringSet("seen_celebrations_u1", emptySet())
            .orEmpty()
        assertTrue(storedAfterRead.size <= 500)

        // markSeen with an already-seen id still prunes.
        celebrationPrefs.edit()
            .putStringSet("seen_celebrations_u1", bulk)
            .commit()
        GroupCelebrationStore.markSeen(context, "u1", "keep-me")
        val storedAfterMark = celebrationPrefs
            .getStringSet("seen_celebrations_u1", emptySet())
            .orEmpty()
        assertTrue(storedAfterMark.size <= 500)
    }

    // N5) Clipboard dismissal cap + dedupe.
    @Test
    fun clipboardDismissals_capped() {
        val now = System.currentTimeMillis()
        val bulk = (0 until 400).map { i ->
            val code = "A" + i.toString().padStart(5, '0')
            "$code|userA|${now - i}"
        }.toSet()
        val pruned = PendingInviteStore
            .prunedClipboardDismissals(bulk, now)
        assertEquals(256, pruned.size)
        // Duplicates collapse to the newest.
        val dupes = setOf(
            "ABC234|userA|${now - 1_000L}",
            "ABC234|userA|$now",
            "garbage",
            "ABC234|userA|${now - 8L * 24 * 3600 * 1000}"
        )
        assertEquals(
            setOf("ABC234|userA|$now"),
            PendingInviteStore.prunedClipboardDismissals(
                dupes, now
            )
        )
        // Mark path stores bounded.
        invitePrefs.edit()
            .putStringSet("dismissed_clipboard_entries", bulk)
            .commit()
        PendingInviteStore.markClipboardDismissed(
            context, "ZZZ999", "userA", now
        )
        val stored = invitePrefs
            .getStringSet("dismissed_clipboard_entries", emptySet())
            .orEmpty()
        assertTrue(stored.size <= 256)
        assertTrue(
            PendingInviteStore.isClipboardDismissed(
                context, "ZZZ999", "userA", now
            )
        )
    }

    // N5) Pending-delete rounds scale past 40,000.
    @Test
    fun pendingDelete_roundsScaleAndMembersBounded() {
        val rounds = GroupRepository.deleteHistoryMaxRounds(45_000)
        assertTrue(rounds > 100)
        assertTrue(
            rounds * GroupRepository.DELETE_HISTORY_CHUNK_SIZE >=
                55_000
        )
        assertEquals(
            100, GroupRepository.deleteHistoryMaxRounds(0)
        )
        assertEquals(
            listOf("a", "b"),
            GroupRepository.boundedPendingDeleteMembers(
                listOf(" a ", "bad|id", "a", "b", "")
            )
        )
    }

    // N5) Preserved registry dedupe cap keeps last.
    @Test
    fun preservedRegistry_cappedLastWins() {
        val entries = (0 until 600).map { "entry-$it" }
        val deduped = GroupRepository
            .dedupePreservedRegistryEntries(entries, emptySet())
        assertEquals(512, deduped.size)
        assertEquals("entry-599", deduped.last())
        assertEquals("entry-88", deduped.first())
    }

    // N6) Only text-backed bounded clip materializes.
    @Test
    fun clipboardText_boundedTextOnly() {
        assertEquals(
            "ABC234",
            InviteLink.boundedClipboardInviteText("ABC234")
        )
        assertNull(InviteLink.boundedClipboardInviteText(null))
        assertNull(
            InviteLink.boundedClipboardInviteText(
                "x".repeat(10_000)
            )
        )
    }

    // N7) Following-week stamp is not weekend-fresh.
    @Test
    fun weekSnapshotFresh_upperBound() {
        fun millis(date: LocalDate, hour: Int): Long =
            date.atTime(hour, 0)
                .atZone(ZoneId.systemDefault())
                .toInstant()
                .toEpochMilli()
        // 2026-W51 = Mon 14 Dec .. Sun 20 Dec 2026.
        assertTrue(
            GroupCelebrationStore.isWeekSnapshotFresh(
                millis(LocalDate.of(2026, 12, 19), 12),
                "2026-W51"
            )
        )
        assertTrue(
            GroupCelebrationStore.isWeekSnapshotFresh(
                millis(LocalDate.of(2026, 12, 20), 23),
                "2026-W51"
            )
        )
        // Following Monday: corrupt/skewed, not fresh.
        assertFalse(
            GroupCelebrationStore.isWeekSnapshotFresh(
                millis(LocalDate.of(2026, 12, 21), 12),
                "2026-W51"
            )
        )
        // Friday: too early, as before.
        assertFalse(
            GroupCelebrationStore.isWeekSnapshotFresh(
                millis(LocalDate.of(2026, 12, 18), 12),
                "2026-W51"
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
