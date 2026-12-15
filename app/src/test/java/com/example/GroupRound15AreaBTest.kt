package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.groups.GroupFieldStamps
import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.groups.ShareInviteOutcome
import com.example.groups.mergeSelfGroupDays
import com.example.groups.sanitizeGroupMemberDays
import com.example.notifications.top3FreshRanking
import com.example.ui.screens.HistoryListItem
import com.example.ui.screens.applyGroupHistoryWeekFloor
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Round 15 Area B regression tests. Transaction/network/UI
 * paths (invite-publish transaction split, invite-delete
 * transaction, create-collision exhaustion, owner-remove
 * baseline timing, Top 3 mark/post exception, manifest
 * path patterns, aggregate-script deletion) are
 * trace-reviewed; the pure merges, classifiers and
 * header builder are pinned here. Written, not run (per
 * task instruction).
 */
@RunWith(RobolectricTestRunner::class)
class GroupRound15AreaBTest {

    private lateinit var context: Context
    private val today: LocalDate = LocalDate.of(2026, 12, 15)
    private val todayKey: String = today.toString()
    private val weekKey: String = GroupLogic.currentIsoWeekKey(today)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        GroupRepository.resetForTest(context)
    }

    @After
    fun tearDown() {
        GroupRepository.resetForTest(context)
    }

    private fun member(
        userId: String = "a",
        lifetime: Long = 0L,
        weekly: Long = 0L,
        joinedAtMillis: Long = 0L,
        displayName: String = userId
    ) = GroupMemberProgress(
        userId = userId,
        displayName = displayName,
        todayCount = 0L,
        todayDateKey = todayKey,
        lifetimeTotalCount = lifetime,
        weeklyCount = weekly,
        weeklyDateKey = weekKey,
        updatedAtMillis = 100L,
        joinedAtMillis = joinedAtMillis
    )

    private fun group(
        name: String = "Halqa",
        members: List<GroupMemberProgress> = listOf(member()),
        creator: String = "a",
        owners: List<String> = listOf("a"),
        updatedAtMillis: Long = 100L
    ) = GroupItem(
        id = "grp_r15b",
        name = name,
        inviteCode = "ABC234",
        type = GroupType.MAIN_DUROOD,
        creatorUserId = creator,
        ownerUserIds = owners,
        members = members,
        serverTotalCount = members.sumOf { it.lifetimeTotalCount },
        createdAtMillis = 1_700_000_000_000L,
        updatedAtMillis = updatedAtMillis
    )

    // P2-4: self merge is max per day (stale ledger must
    // not undercount a newer doc day); an explicit-reduce
    // marker is the only day below the max, 0 removes it.
    @Test
    fun mergeSelf_maxPerDayReduceMarkerExcepted() {
        val ledger = mapOf(
            "2026-12-14" to 100L,
            "2026-12-13" to 80L,
            "2026-12-12" to 60L
        )
        val doc = mapOf(
            "2026-12-14" to 150L,
            "2026-12-13" to 50L,
            "2026-12-11" to 40L
        )
        assertEquals(
            mapOf(
                "2026-12-14" to 150L,
                "2026-12-13" to 80L,
                "2026-12-12" to 60L,
                "2026-12-11" to 40L
            ),
            mergeSelfGroupDays(ledger, doc)
        )
        assertEquals(
            mapOf(
                "2026-12-14" to 30L,
                "2026-12-12" to 60L,
                "2026-12-11" to 40L
            ),
            mergeSelfGroupDays(
                ledger, doc,
                explicitReduceDays = mapOf(
                    "2026-12-14" to 30L,
                    "2026-12-13" to 0L
                )
            )
        )
    }

    // P3-8: sanitize trims pre-join days first, then the
    // mixed-attribution join day, then post-join days.
    @Test
    fun sanitize_trimPrefersPreJoinThenJoinDay() {
        val joined = LocalDate.of(2026, 12, 10)
            .atTime(12, 0)
            .atZone(ZoneId.systemDefault())
            .toInstant().toEpochMilli()
        val days = mapOf(
            "2026-12-01" to 50L, // pre-join: cannot be group
            "2026-12-10" to 50L, // join day: mixed
            "2026-12-11" to 50L // post-join
        )
        val cap100 = member(
            lifetime = 100L, weekly = 1_000L,
            joinedAtMillis = joined
        )
        assertEquals(
            mapOf("2026-12-10" to 50L, "2026-12-11" to 50L),
            sanitizeGroupMemberDays(days, cap100, today)
        )
        val cap75 = member(
            lifetime = 75L, weekly = 1_000L,
            joinedAtMillis = joined
        )
        assertEquals(
            mapOf("2026-12-10" to 25L, "2026-12-11" to 50L),
            sanitizeGroupMemberDays(days, cap75, today)
        )
    }

    // P3-8 documented limit: with no join date and a leak
    // on an ordinary recent day, the data cannot tell leak
    // from legit old history — oldest-first stands and the
    // total stays capped (never inflated).
    @Test
    fun sanitize_unknownJoinOldestFirstLimit() {
        val days = mapOf(
            "2026-12-01" to 50L,
            "2026-12-14" to 50L
        )
        val row = member(lifetime = 50L, weekly = 50L)
        val sanitized = sanitizeGroupMemberDays(days, row, today)
        assertEquals(50L, sanitized.values.sum())
        assertEquals(mapOf("2026-12-14" to 50L), sanitized)
    }

    // P2-5: week-floor excess creates today's headers when
    // no day rows exist; lifts existing ones; never inserts
    // a week under a collapsed month.
    @Test
    fun groupHistoryWeekFloor_createsHeaders() {
        val ym = YearMonth.of(2026, 12)
        val created = applyGroupHistoryWeekFloor(
            built = emptyList(), excess = 70L,
            currentYearMonth = ym, currentWeek = 3,
            monthExpanded = true, weekExpanded = true
        )
        assertEquals(2, created.size)
        val month = created[0] as HistoryListItem.MonthHeader
        val week = created[1] as HistoryListItem.WeekHeader
        assertEquals(70L, month.total)
        assertEquals(0, month.dayCount)
        assertEquals(70L, week.total)
        assertEquals(0, week.dayCount)

        val collapsed = applyGroupHistoryWeekFloor(
            built = listOf(
                HistoryListItem.MonthHeader(ym, 10L, 1, false)
            ),
            excess = 70L, currentYearMonth = ym, currentWeek = 3,
            monthExpanded = false, weekExpanded = true
        )
        assertEquals(1, collapsed.size)
        assertEquals(
            80L,
            (collapsed[0] as HistoryListItem.MonthHeader).total
        )

        val expandedNoWeek = applyGroupHistoryWeekFloor(
            built = listOf(
                HistoryListItem.MonthHeader(ym, 10L, 1, true),
                HistoryListItem.WeekHeader(ym, 2, 10L, 1, true)
            ),
            excess = 70L, currentYearMonth = ym, currentWeek = 3,
            monthExpanded = true, weekExpanded = true
        )
        assertEquals(3, expandedNoWeek.size)
        assertEquals(
            80L,
            (expandedNoWeek[0] as HistoryListItem.MonthHeader).total
        )
        assertEquals(
            70L,
            (expandedNoWeek[1] as HistoryListItem.WeekHeader).total
        )
        assertEquals(
            10L,
            (expandedNoWeek[2] as HistoryListItem.WeekHeader).total
        )

        // No excess: untouched.
        assertTrue(
            applyGroupHistoryWeekFloor(
                emptyList(), 0L, ym, 3,
                monthExpanded = true, weekExpanded = true
            ).isEmpty()
        )
    }

    // P2-2: publish verdicts — proven non-member / gone
    // block the share; non-creator member / unproven share
    // with the warning; missing group is only gone when no
    // pending create explains it.
    @Test
    fun invitePublish_shareVerdicts() {
        val r = GroupRepository.InvitePublishResult.entries
            .associateWith {
                GroupRepository.shareOutcomeForInvitePublishResult(it)
            }
        assertEquals(
            ShareInviteOutcome.Published,
            r[GroupRepository.InvitePublishResult.Published]
        )
        assertEquals(
            ShareInviteOutcome.BlockedCollision,
            r[GroupRepository.InvitePublishResult.Collision]
        )
        assertEquals(
            ShareInviteOutcome.BlockedNotMember,
            r[GroupRepository.InvitePublishResult.NotMember]
        )
        assertEquals(
            ShareInviteOutcome.BlockedNotMember,
            r[GroupRepository.InvitePublishResult.GroupGone]
        )
        assertEquals(
            ShareInviteOutcome.Unpublished,
            r[GroupRepository.InvitePublishResult.NotCreatorMember]
        )
        assertEquals(
            ShareInviteOutcome.Unpublished,
            r[GroupRepository.InvitePublishResult.Unproven]
        )
        assertEquals(
            GroupRepository.InvitePublishResult.Unproven,
            GroupRepository.invitePublishMissingGroupResult(true)
        )
        assertEquals(
            GroupRepository.InvitePublishResult.GroupGone,
            GroupRepository.invitePublishMissingGroupResult(false)
        )
    }

    // P2-3: superseded publish entries are exactly this
    // group's entries keyed to anyone but the current
    // creator (legacy bare included); other groups stay.
    @Test
    fun invitePublish_supersededEntries() {
        val entries = setOf(
            "grp_1|oldCreator",
            "grp_1|newCreator",
            "grp_1",
            "grp_2|oldCreator",
            "grp_10|oldCreator"
        )
        assertEquals(
            setOf("grp_1|oldCreator", "grp_1"),
            GroupRepository.supersededPendingInvitePublishEntries(
                entries, "grp_1", "newCreator"
            )
        )
        assertEquals(
            emptySet<String>(),
            GroupRepository.supersededPendingInvitePublishEntries(
                setOf("grp_1|newCreator"), "grp_1", "newCreator"
            )
        )
    }

    // P3-1: invite-delete verdicts.
    @Test
    fun inviteDelete_decisions() {
        assertEquals(
            GroupRepository.InviteDeleteDecision.DoneVoid,
            GroupRepository.inviteDeleteDecision(false, "", "grp_1")
        )
        assertEquals(
            GroupRepository.InviteDeleteDecision.DoneVoid,
            GroupRepository.inviteDeleteDecision(
                true, "grp_other", "grp_1"
            )
        )
        assertEquals(
            GroupRepository.InviteDeleteDecision.Delete,
            GroupRepository.inviteDeleteDecision(
                true, "grp_1", "grp_1"
            )
        )
        // Malformed (points nowhere): cleanup delete.
        assertEquals(
            GroupRepository.InviteDeleteDecision.Delete,
            GroupRepository.inviteDeleteDecision(true, "", "grp_1")
        )
    }

    // P3-7: an adopted outcome value never inherits a
    // future local stamp; a preserved local value keeps
    // its own.
    @Test
    fun outcomeStamps_noFutureLocalInheritance() {
        val local = group(name = "Optimistic")
            .withFieldStamps(9_999L, GroupFieldStamps.NAME)
        val outcome = group(name = "Cloud", updatedAtMillis = 500L)
            .withFieldStamps(400L, GroupFieldStamps.NAME)
        val adopted = GroupRepository.mergeOutcomeGroup(local, outcome)
        assertEquals("Cloud", adopted.name)
        assertEquals(500L, adopted.fieldStamp(GroupFieldStamps.NAME))

        val preserved = GroupRepository.mergeOutcomeGroup(
            local, outcome, preserveName = true
        )
        assertEquals("Optimistic", preserved.name)
        assertEquals(
            9_999L, preserved.fieldStamp(GroupFieldStamps.NAME)
        )
    }

    // P3-2: backup/local decode validates ID shape —
    // bad group id refuses the entry, bad member/owner ids
    // drop, an over-long creator blanks instead of
    // truncating into an alias.
    @Test
    fun decode_idShapeValidated() {
        val base = group(
            members = listOf(member("a"), member("b")),
            owners = listOf("a", "b")
        )
        val valid = GroupRepository.encodeGroupForBackup(base)
        val decoded = GroupRepository.decodeGroupFromBackup(
            JSONObject(valid.toString())
        )
        assertEquals("grp_r15b", decoded?.id)
        assertEquals(listOf("a", "b"), decoded?.members?.map { it.userId })

        val badGroupId = JSONObject(valid.toString())
            .put("id", "grp|evil")
        assertNull(GroupRepository.decodeGroupFromBackup(badGroupId))

        val badMember = JSONObject(valid.toString())
        badMember.getJSONArray("members")
            .getJSONObject(1).put("userId", "b|evil")
        badMember.put(
            "ownerUserIds",
            org.json.JSONArray(listOf("a", "b|evil"))
        )
        val decodedBadMember =
            GroupRepository.decodeGroupFromBackup(badMember)
        assertEquals(
            listOf("a"),
            decodedBadMember?.members?.map { it.userId }
        )
        assertEquals(
            listOf("a"), decodedBadMember?.effectiveOwnerUserIds()
        )

        val longCreator = JSONObject(valid.toString())
            .put("creatorUserId", "x".repeat(200))
        assertEquals(
            "",
            GroupRepository.decodeGroupFromBackup(longCreator)
                ?.creatorUserId
        )
    }

    // P3-4: Top 3 re-ranking against fresh rows — removed
    // members drop, fresh names win; an unfetched new
    // member or a moved join date returns null (retry).
    @Test
    fun top3_freshRanking() {
        val now = LocalDate.now()
        val weekStart = now.minusDays(13)
        val weekEnd = weekStart.plusDays(6)
        val dayKey = weekStart.toString()
        fun row(uid: String, name: String) = GroupMemberProgress(
            userId = uid,
            displayName = name,
            todayCount = 0L,
            todayDateKey = now.toString(),
            lifetimeTotalCount = 100_000L,
            weeklyCount = 100_000L,
            weeklyDateKey = GroupLogic.currentIsoWeekKey(now),
            updatedAtMillis = 100L,
            joinedAtMillis = 0L
        )
        val fetched = mapOf(
            "a" to (0L to mapOf(dayKey to 300L)),
            "b" to (0L to mapOf(dayKey to 200L)),
            "c" to (0L to mapOf(dayKey to 999L))
        )
        // c removed since the fetch; b renamed.
        val ranked = top3FreshRanking(
            freshMembers = listOf(row("a", "Amina"), row("b", "Bilal")),
            fetchedDays = fetched,
            groupCreatedAtMillis = 0L,
            weekStart = weekStart,
            weekEnd = weekEnd
        )
        assertEquals(
            listOf(
                Triple("a", "Amina", 300L),
                Triple("b", "Bilal", 200L)
            ),
            ranked
        )
        // d joined mid-run: days never fetched -> retry.
        assertNull(
            top3FreshRanking(
                freshMembers = listOf(
                    row("a", "Amina"), row("d", "Danish")
                ),
                fetchedDays = fetched,
                groupCreatedAtMillis = 0L,
                weekStart = weekStart,
                weekEnd = weekEnd
            )
        )
        // Join date moved since the fetch -> retry.
        assertNull(
            top3FreshRanking(
                freshMembers = listOf(
                    row("a", "Amina").copy(joinedAtMillis = 123L)
                ),
                fetchedDays = fetched,
                groupCreatedAtMillis = 0L,
                weekStart = weekStart,
                weekEnd = weekEnd
            )
        )
    }
}
