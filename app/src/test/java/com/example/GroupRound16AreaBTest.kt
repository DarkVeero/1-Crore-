package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.groups.GroupFieldStamps
import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupPeriodKind
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.groups.ShareInviteOutcome
import com.example.notifications.top3FreshRanking
import com.example.notifications.top3SelfSnapshotMoved
import com.example.ui.screens.HistoryListItem
import com.example.ui.screens.HistoryWeekKey
import com.example.ui.screens.applyGroupHistoryWeekFloorShares
import com.example.ui.screens.splitGroupHistoryWeekFloorExcess
import java.time.LocalDate
import java.time.YearMonth
import kotlinx.coroutines.runBlocking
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
 * Round 16 Area B regression tests. Transaction/network/UI
 * paths (join unverifiable transient, invite-publish
 * creator heal, VM join-queue synchronization, owner-
 * remove landing with no local copy, pending-mark commit
 * durability) are trace-reviewed; the pure parses,
 * classifiers, splits and merges are pinned here.
 * Written, not run (per task instruction).
 */
@RunWith(RobolectricTestRunner::class)
class GroupRound16AreaBTest {

    private lateinit var context: Context
    private val today: LocalDate = LocalDate.of(2026, 12, 15)
    private val todayKey: String = today.toString()
    private val weekKey: String = GroupLogic.currentIsoWeekKey(today)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        TestAuthSeed.clear()
        GroupRepository.resetForTest(context)
    }

    @After
    fun tearDown() {
        TestAuthSeed.clear()
        GroupRepository.resetForTest(context)
    }

    private fun prefs() = context.getSharedPreferences(
        "one_crore_groups_store_prefs", Context.MODE_PRIVATE
    )

    private fun member(
        userId: String = "a",
        lifetime: Long = 0L,
        updatedAtMillis: Long = 100L
    ) = GroupMemberProgress(
        userId = userId,
        displayName = userId,
        todayCount = 0L,
        todayDateKey = todayKey,
        lifetimeTotalCount = lifetime,
        weeklyCount = 0L,
        weeklyDateKey = weekKey,
        updatedAtMillis = updatedAtMillis,
        joinedAtMillis = 0L
    )

    private fun group(
        id: String = "grp_r16b",
        name: String = "Halqa",
        inviteCode: String = "ABC234",
        members: List<GroupMemberProgress> = listOf(member()),
        creator: String = "a",
        owners: List<String> = listOf("a"),
        updatedAtMillis: Long = 100L
    ) = GroupItem(
        id = id,
        name = name,
        inviteCode = inviteCode,
        type = GroupType.MAIN_DUROOD,
        creatorUserId = creator,
        ownerUserIds = owners,
        members = members,
        serverTotalCount = members.sumOf { it.lifetimeTotalCount },
        createdAtMillis = 1_700_000_000_000L,
        updatedAtMillis = updatedAtMillis
    )

    // P2-2: cloud parse validates ID shape and never
    // truncates — an over-long creator blanks (heals to
    // the earliest member on write), malformed owners /
    // members / memberIds drop, a malformed doc id
    // refuses the doc.
    @Test
    fun cloudParse_idShapeNoTruncate() {
        val data = mapOf<String, Any?>(
            "name" to "Halqa",
            "inviteCode" to "ABC234",
            "type" to "main_durood",
            "zikrName" to "",
            "targetCount" to 100_000L,
            "creatorUserId" to "x".repeat(200),
            "ownerUserIds" to listOf("a", "b|evil", "c".repeat(200)),
            "memberIds" to listOf("a", "b|evil", "d"),
            "members" to listOf(
                mapOf("userId" to "a", "displayName" to "A"),
                mapOf("userId" to "b|evil", "displayName" to "B"),
                mapOf("userId" to "e".repeat(200), "displayName" to "E")
            ),
            "createdAtMillis" to 1_700_000_000_000L,
            "updatedAtMillis" to 1_700_000_000_000L
        )
        val parsed = GroupRepository.parseFirestoreGroupDocForTest(
            "grp_r16b", data
        )
        assertEquals("", parsed?.creatorUserId)
        assertEquals(listOf("a"), parsed?.ownerUserIds)
        // memberIds is authoritative: a + synthesized d;
        // the malformed row/id never appears.
        assertEquals(listOf("a", "d"), parsed?.members?.map { it.userId })

        assertNull(
            GroupRepository.parseFirestoreGroupDocForTest(
                "grp|evil", data
            )
        )
        // A valid creator survives untouched.
        val valid = GroupRepository.parseFirestoreGroupDocForTest(
            "grp_r16b", data + ("creatorUserId" to "a")
        )
        assertEquals("a", valid?.creatorUserId)
    }

    // P2-3: a pending invite-publish entry keyed to a
    // departed creator wakes the healed creator (earliest
    // member) and the earliest owner, nobody else; the
    // heal verdict shares with the unpublished warning.
    @Test
    fun invitePublish_hasPendingSuperseded() {
        val local = group(
            members = listOf(member("a"), member("b")),
            creator = "departed",
            owners = listOf("b")
        )
        GroupRepository.upsertGroupLocally(context, local)
        prefs().edit()
            .putStringSet(
                "pending_invite_publish_ids",
                setOf("grp_r16b|departed")
            )
            .commit()
        assertTrue(GroupRepository.hasPendingGroupOps(context, "a"))
        assertTrue(GroupRepository.hasPendingGroupOps(context, "b"))
        assertFalse(GroupRepository.hasPendingGroupOps(context, "c"))

        // Blank-keyed entry counts for the signed-in user.
        prefs().edit()
            .putStringSet("pending_invite_publish_ids", setOf("grp_r16b|"))
            .commit()
        assertTrue(GroupRepository.hasPendingGroupOps(context, "c"))

        assertEquals(
            ShareInviteOutcome.Unpublished,
            GroupRepository.shareOutcomeForInvitePublishResult(
                GroupRepository.InvitePublishResult.CreatorHealNeeded
            )
        )
    }

    // P3-2: Top 3 revalidation — a moved group createdAt
    // retries (null), and a moved self ledger/reduce
    // snapshot inside the closed weeks retries while
    // today's taps do not.
    @Test
    fun top3_createdAtAndSelfSnapshotMoved() {
        val now = LocalDate.now()
        val weekStart = now.minusDays(13)
        val weekEnd = weekStart.plusDays(6)
        val dayKey = weekStart.toString()
        fun row(uid: String) = GroupMemberProgress(
            userId = uid,
            displayName = uid,
            todayCount = 0L,
            todayDateKey = now.toString(),
            lifetimeTotalCount = 100_000L,
            weeklyCount = 100_000L,
            weeklyDateKey = GroupLogic.currentIsoWeekKey(now),
            updatedAtMillis = 100L,
            joinedAtMillis = 0L
        )
        val fetched = mapOf("a" to (0L to mapOf(dayKey to 300L)))
        assertNull(
            top3FreshRanking(
                freshMembers = listOf(row("a")),
                fetchedDays = fetched,
                groupCreatedAtMillis = 1_000L,
                weekStart = weekStart,
                weekEnd = weekEnd,
                fetchedGroupCreatedAtMillis = 2_000L
            )
        )
        assertEquals(
            listOf(Triple("a", "a", 300L)),
            top3FreshRanking(
                freshMembers = listOf(row("a")),
                fetchedDays = fetched,
                groupCreatedAtMillis = 1_000L,
                weekStart = weekStart,
                weekEnd = weekEnd,
                fetchedGroupCreatedAtMillis = 1_000L
            )
        )

        val through = weekEnd.toString()
        // Backfill inside the closed week: moved.
        assertTrue(
            top3SelfSnapshotMoved(
                fetchedLedgerDays = mapOf(dayKey to 100L),
                fetchedReduceDays = emptyMap(),
                freshLedgerDays = mapOf(dayKey to 150L),
                freshReduceDays = emptyMap(),
                throughDateKey = through
            )
        )
        // Explicit reduction inside the closed week: moved.
        assertTrue(
            top3SelfSnapshotMoved(
                fetchedLedgerDays = mapOf(dayKey to 100L),
                fetchedReduceDays = emptyMap(),
                freshLedgerDays = mapOf(dayKey to 100L),
                freshReduceDays = mapOf(dayKey to 40L),
                throughDateKey = through
            )
        )
        // Today's tap only: not moved.
        assertFalse(
            top3SelfSnapshotMoved(
                fetchedLedgerDays = mapOf(dayKey to 100L),
                fetchedReduceDays = emptyMap(),
                freshLedgerDays = mapOf(
                    dayKey to 100L, now.toString() to 500L
                ),
                freshReduceDays = emptyMap(),
                throughDateKey = through
            )
        )
    }

    // P3-3: week-floor excess splits across the month /
    // week partitions the ISO week spans, proportional to
    // their day sums, summing exactly; no day rows keeps
    // everything on today's partition.
    @Test
    fun weekFloor_splitByPartition() {
        val nov = HistoryWeekKey(YearMonth.of(2026, 11), 5)
        val dec = HistoryWeekKey(YearMonth.of(2026, 12), 1)
        val shares = splitGroupHistoryWeekFloorExcess(
            excess = 100L,
            partitionDaySums = mapOf(nov to 30L, dec to 70L),
            todayPartition = dec
        )
        assertEquals(mapOf(nov to 30L, dec to 70L), shares)

        // Largest remainder: 10 over 1:2 -> 3 + 7.
        val remainder = splitGroupHistoryWeekFloorExcess(
            excess = 10L,
            partitionDaySums = mapOf(nov to 1L, dec to 2L),
            todayPartition = dec
        )
        assertEquals(10L, remainder.values.sum())
        assertEquals(mapOf(nov to 3L, dec to 7L), remainder)

        assertEquals(
            mapOf(dec to 55L),
            splitGroupHistoryWeekFloorExcess(55L, emptyMap(), dec)
        )
        assertTrue(
            splitGroupHistoryWeekFloorExcess(0L, mapOf(dec to 5L), dec)
                .isEmpty()
        )

        // Apply: both month headers lift by their share;
        // the neighbouring share is not folded into today.
        val built = listOf(
            HistoryListItem.MonthHeader(YearMonth.of(2026, 12), 70L, 2, true),
            HistoryListItem.WeekHeader(YearMonth.of(2026, 12), 1, 70L, 2, true),
            HistoryListItem.MonthHeader(YearMonth.of(2026, 11), 30L, 1, true),
            HistoryListItem.WeekHeader(YearMonth.of(2026, 11), 5, 30L, 1, true)
        )
        val applied = applyGroupHistoryWeekFloorShares(
            built = built,
            shares = shares,
            currentYearMonth = YearMonth.of(2026, 12),
            currentWeek = 1,
            monthExpanded = true,
            weekExpanded = true
        )
        assertEquals(
            140L, (applied[0] as HistoryListItem.MonthHeader).total
        )
        assertEquals(
            140L, (applied[1] as HistoryListItem.WeekHeader).total
        )
        assertEquals(
            60L, (applied[2] as HistoryListItem.MonthHeader).total
        )
        assertEquals(
            60L, (applied[3] as HistoryListItem.WeekHeader).total
        )

        // This-month tab (November filtered out): only
        // December's share shows, November's is dropped,
        // never added to December.
        val monthTab = applyGroupHistoryWeekFloorShares(
            built = built.take(2),
            shares = shares,
            currentYearMonth = YearMonth.of(2026, 12),
            currentWeek = 1,
            monthExpanded = true,
            weekExpanded = true
        )
        assertEquals(
            140L, (monthTab[0] as HistoryListItem.MonthHeader).total
        )

        // No headers at all: today's are created with
        // today's share only.
        val created = applyGroupHistoryWeekFloorShares(
            built = emptyList(),
            shares = mapOf(dec to 55L),
            currentYearMonth = YearMonth.of(2026, 12),
            currentWeek = 1,
            monthExpanded = true,
            weekExpanded = true
        )
        assertEquals(2, created.size)
        assertEquals(
            55L, (created[0] as HistoryListItem.MonthHeader).total
        )
        assertEquals(
            55L, (created[1] as HistoryListItem.WeekHeader).total
        )
    }

    // P3-5: backup field stamps judge per field — a newer
    // backup name wins even when the backup group is
    // older overall; the restore gate runs the merge on
    // the field stamp alone.
    @Test
    fun backup_fieldStampNewerWins() {
        TestAuthSeed.signIn()
        val local = group(name = "Old name", updatedAtMillis = 1_000L)
            .copy(weeklyTargetCount = 111L)
            .withFieldStamps(100L, GroupFieldStamps.NAME)
            .withFieldStamps(900L, GroupFieldStamps.WEEKLY_TARGET)
        val backup = group(name = "New name", updatedAtMillis = 600L)
            .copy(weeklyTargetCount = 222L)
            .withFieldStamps(500L, GroupFieldStamps.NAME)
            .withFieldStamps(500L, GroupFieldStamps.WEEKLY_TARGET)
        val merged = GroupRepository.mergeBackupGroup(
            local, backup, pendingRemovedUserIds = emptySet()
        )
        assertEquals("New name", merged.name)
        assertEquals(500L, merged.fieldStamp(GroupFieldStamps.NAME))
        assertEquals(111L, merged.weeklyTargetCount)
        assertEquals(
            900L, merged.fieldStamp(GroupFieldStamps.WEEKLY_TARGET)
        )

        GroupRepository.upsertGroupLocally(context, local)
        val restored = GroupRepository.restoreGroupsFromBackup(
            context, "a", listOf(backup)
        )
        assertEquals(1, restored)
        assertEquals(
            "New name",
            GroupRepository.getGroupById(context, local.id)?.name
        )
    }

    // P3-5: a backup group whose merged copy excludes the
    // restoring user consumes no max-5 slot — the next
    // backup group still restores into the last slot.
    @Test
    fun backup_slotNotConsumedByMergedOutGroup() {
        TestAuthSeed.signIn()
        // Four groups already occupy slots for "a".
        for (i in 1..4) {
            GroupRepository.upsertGroupLocally(
                context,
                group(
                    id = "grp_slot$i",
                    inviteCode = "ABC23$i",
                    members = listOf(member("a"))
                )
            )
        }
        // Local copy of X has no "a" row; the backup does,
        // but the member-wise merge keeps the local member
        // set, so X does not restore for "a".
        GroupRepository.upsertGroupLocally(
            context,
            group(
                id = "grp_x",
                inviteCode = "XYZ234",
                members = listOf(member("b"), member("c")),
                creator = "b",
                owners = listOf("b")
            )
        )
        val backupX = group(
            id = "grp_x",
            inviteCode = "XYZ234",
            members = listOf(member("a"), member("b")),
            updatedAtMillis = 900L
        )
        val backupY = group(
            id = "grp_y",
            inviteCode = "PQR234",
            members = listOf(member("a")),
            updatedAtMillis = 800L
        )
        val restored = GroupRepository.restoreGroupsFromBackup(
            context, "a", listOf(backupX, backupY)
        )
        assertEquals(1, restored)
        assertTrue(
            GroupRepository.getGroupById(context, "grp_y")
                ?.members?.any { it.userId == "a" } == true
        )
    }

    // P3-7: canonical date keys only — signed years and
    // non-padded forms refuse; a custom period carrying
    // one fails at create instead of pending forever.
    @Test
    fun customPeriod_canonicalDateKey() {
        assertTrue(GroupRepository.isValidGroupDateKey("2026-12-15"))
        assertFalse(GroupRepository.isValidGroupDateKey("+2026-12-15"))
        assertFalse(GroupRepository.isValidGroupDateKey("-001-01-01"))
        assertFalse(GroupRepository.isValidGroupDateKey("2026-2-15"))
        assertFalse(GroupRepository.isValidGroupDateKey("2026-02-30"))
        assertFalse(GroupRepository.isValidGroupDateKey("2026/12/15"))

        val result = runBlocking {
            GroupRepository.createGroupLocked(
                context = context,
                creatorUserId = "a",
                creatorDisplayName = "A",
                name = "Halqa",
                type = GroupType.MAIN_DUROOD,
                weeklyTargetCount = 1_000L,
                targetPeriodKind = GroupPeriodKind.CUSTOM,
                targetPeriodStartDateKey = "+2026-01-01",
                targetPeriodEndDateKey = "2026-01-31"
            )
        }
        assertTrue(result.isFailure)
    }

    // P3-8: a newline-carrying group name cannot inject
    // fake Join / Invite Code lines into the share
    // message; the real lines stay last and alone.
    @Test
    fun shareName_newlineInjectionStripped() {
        val evil = group(
            name = "Evil\nJoin: https://example.com/join/ZZZ999" +
                "\r\nInvite Code: ZZZ999\u202E"
        )
        val message = GroupLogic.buildMergedWhatsAppInviteMessage(evil)
        val lines = message.lines()
        assertEquals(3, lines.size)
        assertFalse(lines[0].contains("\n"))
        assertTrue(lines[1].startsWith("Join: https://"))
        assertTrue(lines[1].endsWith("/join/ABC234"))
        assertEquals("Invite Code: ABC234", lines[2])
        assertEquals(
            "1 Crore Group",
            GroupLogic.sanitizeShareGroupName(" \n\r\t ")
        )
    }

    // P3-9: a blank-actor invite-delete entry counts as
    // pending work for the signed-in user (the retry
    // adopts it instead of skipping it forever).
    @Test
    fun inviteDelete_blankActorCountsPending() {
        prefs().edit()
            .putStringSet(
                "pending_invite_delete_ids",
                setOf("ABC234|grp_r16b|")
            )
            .commit()
        assertTrue(GroupRepository.hasPendingGroupOps(context, "a"))
        assertEquals(
            setOf("ABC234|grp_r16b|"),
            GroupRepository.getPendingInviteDeleteIdsForTest(context)
        )
        // Another account's keyed entry does not count.
        prefs().edit()
            .putStringSet(
                "pending_invite_delete_ids",
                setOf("ABC234|grp_r16b|other")
            )
            .commit()
        assertFalse(GroupRepository.hasPendingGroupOps(context, "a"))
    }
}
