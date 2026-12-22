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
import com.example.groups.PendingInviteSaveResult
import com.example.groups.PendingInviteStore
import com.example.groups.ShareInviteOutcome
import com.example.notifications.GroupWeeklyTop3Worker
import com.example.notifications.rankClosedWeekTopThreeByMember
import com.example.sync.SyncWorker
import java.time.LocalDate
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
 * Round 14 Area B regression tests. Transaction/network/UI
 * paths (pending-create transaction, VM actor fence,
 * Top 3 worker rechecks, invite-publish transaction,
 * landing page storage probe, dialog keying) are
 * trace-reviewed; the pure merges, prefs-level fixes and
 * classifiers are pinned here. Written, not run (per task
 * instruction).
 */
@RunWith(RobolectricTestRunner::class)
class GroupRound14AreaBTest {

    private lateinit var context: Context
    private val today: LocalDate = LocalDate.now()
    private val todayKey: String = today.toString()
    private val weekKey: String = GroupLogic.currentIsoWeekKey(today)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        TestAuthSeed.clear()
        GroupRepository.resetForTest(context)
        context.getSharedPreferences("pending_invite", Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences(
            "one_crore_group_top3_prefs", Context.MODE_PRIVATE
        ).edit().clear().commit()
    }

    @After
    fun tearDown() {
        TestAuthSeed.clear()
        GroupRepository.resetForTest(context)
        context.getSharedPreferences("pending_invite", Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences(
            "one_crore_group_top3_prefs", Context.MODE_PRIVATE
        ).edit().clear().commit()
    }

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
        id: String = "grp_r14b",
        name: String = "Halqa",
        inviteCode: String = "ABC234",
        members: List<GroupMemberProgress> = listOf(member()),
        creator: String = "a",
        owners: List<String> = listOf("a"),
        updatedAtMillis: Long = 100L,
        weeklyTargetCount: Long? = null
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
        updatedAtMillis = updatedAtMillis,
        weeklyTargetCount = weeklyTargetCount
    )

    private fun prefs() = context.getSharedPreferences(
        "one_crore_groups_store_prefs", Context.MODE_PRIVATE
    )

    // P3-6: a local tap (newer group timestamp, no field
    // stamps) must not keep stale name/target/owners/code
    // over the cloud copy.
    @Test
    fun fieldMerge_cloudWinsStaleLocalFields() {
        val local = group(
            name = "Old name",
            inviteCode = "OLD234",
            members = listOf(member("a"), member("b")),
            owners = listOf("a", "b"),
            updatedAtMillis = 9_999L,
            weeklyTargetCount = 100L
        )
        val remote = group(
            name = "New name",
            inviteCode = "NEW234",
            members = listOf(member("a"), member("b")),
            owners = listOf("a"),
            updatedAtMillis = 500L,
            weeklyTargetCount = 200L
        )
        val merged = GroupRepository.mergeRemoteAndLocalGroup(local, remote)
        assertEquals("New name", merged.name)
        assertEquals("NEW234", merged.inviteCode)
        assertEquals(listOf("a"), merged.effectiveOwnerUserIds())
        assertEquals(200L, merged.weeklyTargetCount)
    }

    // P3-6: a field stamped locally AFTER the cloud doc
    // wins; unstamped fields still take the cloud value.
    @Test
    fun fieldMerge_newerLocalStampWins() {
        val local = group(
            name = "Local rename",
            inviteCode = "OLD234",
            updatedAtMillis = 9_999L,
            weeklyTargetCount = 100L
        ).withFieldStamps(600L, GroupFieldStamps.NAME)
        val remote = group(
            name = "Cloud name",
            inviteCode = "NEW234",
            updatedAtMillis = 500L,
            weeklyTargetCount = 200L
        )
        val merged = GroupRepository.mergeRemoteAndLocalGroup(local, remote)
        assertEquals("Local rename", merged.name)
        assertEquals("NEW234", merged.inviteCode)
        assertEquals(200L, merged.weeklyTargetCount)
        // Adopted cloud fields are stamped at the cloud
        // version so a later stale snapshot cannot revert.
        assertEquals(500L, merged.fieldStamp(GroupFieldStamps.INVITE_CODE))
        assertEquals(600L, merged.fieldStamp(GroupFieldStamps.NAME))
    }

    // P2-7: missing/unparseable pending value is NOT a
    // removal; stored "0" is.
    @Test
    fun pendingWeeklyTargetIntent_missingIsNotRemoval() {
        assertEquals(
            null to false,
            GroupRepository.pendingWeeklyTargetIntent("0", 500L)
        )
        assertEquals(
            700L to false,
            GroupRepository.pendingWeeklyTargetIntent("700", 500L)
        )
        assertEquals(
            500L to true,
            GroupRepository.pendingWeeklyTargetIntent(null, 500L)
        )
        assertEquals(
            500L to true,
            GroupRepository.pendingWeeklyTargetIntent("junk", 500L)
        )
        assertEquals(
            null to true,
            GroupRepository.pendingWeeklyTargetIntent("-5", null)
        )
    }

    // P2-5: preserved registry entries dedupe by id, live
    // wins, whole-array expands, id-less entries survive.
    @Test
    fun preservedRegistry_dedupeLiveWins() {
        val live = """{"id":"grp_live","name":"Live"}"""
        val staleDup = """{"id":"grp_live","name":"Stale"}"""
        val otherOld = """{"id":"grp_other","name":"Old"}"""
        val otherNew = """{"id":"grp_other","name":"New"}"""
        val wholeArray = """[$staleDup,$otherOld]"""
        val result = GroupRepository.dedupePreservedRegistryEntries(
            listOf(wholeArray, otherNew, "not json at all", live),
            liveGroupIds = setOf("grp_live")
        )
        assertFalse(result.any { it.contains("grp_live") })
        assertEquals(
            listOf(otherNew, "not json at all"),
            result
        )
    }

    // P2-6: removeGroupLocally with NO local copy still
    // clears the user's stale state, but pending
    // delete/leave survive.
    @Test
    fun removeGroupLocally_noCopyClearsStaleState() {
        val groupId = "grp_gone"
        prefs().edit()
            .putStringSet(
                "dirty_group_sync_ids", setOf("$groupId|a")
            )
            .putStringSet(
                "pending_delete_sync_ids", setOf("$groupId|a")
            )
            .putStringSet(
                "pending_leave_sync_ids", setOf("$groupId|a")
            )
            .putString(
                "last_synced_member_$groupId|a",
                "1|1|$todayKey|1|$weekKey|50"
            )
            .putString(
                "group_daily_ledger_json",
                """{"a":{"$groupId":{"$todayKey":5}}}"""
            )
            .commit()
        GroupRepository.removeGroupLocally(context, groupId, "a")
        assertFalse(
            groupId in GroupRepository.getDirtyGroupSyncIds(context, "a")
        )
        assertNull(
            GroupRepository.readLastSyncedMemberForTest(
                context, groupId, "a"
            )
        )
        assertTrue(
            GroupRepository.readGroupDailyLedgerForGroup(
                context, groupId, "a"
            ).isEmpty()
        )
        // Pending delete/leave are still owed.
        assertTrue(
            "$groupId|a" in prefs().getStringSet(
                "pending_delete_sync_ids", emptySet()
            ).orEmpty()
        )
        assertTrue(
            "$groupId|a" in prefs().getStringSet(
                "pending_leave_sync_ids", emptySet()
            ).orEmpty()
        )
    }

    // P2-8: backup merge never resurrects a backup-only /
    // pending-removed member, never drops a local member,
    // keeps local owners, and takes the newer row.
    @Test
    fun backupMerge_memberWiseNoResurrection() {
        val local = group(
            members = listOf(
                member("a", lifetime = 10L, updatedAtMillis = 100L),
                member("c", lifetime = 30L, updatedAtMillis = 100L)
            ),
            owners = listOf("a"),
            updatedAtMillis = 100L
        )
        val backup = group(
            name = "Backup name",
            members = listOf(
                member("a", lifetime = 99L, updatedAtMillis = 200L),
                member("b", lifetime = 20L, updatedAtMillis = 200L)
            ),
            owners = listOf("a", "b"),
            updatedAtMillis = 200L
        )
        val merged = GroupRepository.mergeBackupGroup(
            local, backup, pendingRemovedUserIds = setOf("b")
        )
        assertEquals(
            setOf("a", "c"),
            merged.members.map { it.userId }.toSet()
        )
        assertEquals(
            99L,
            merged.members.first { it.userId == "a" }.lifetimeTotalCount
        )
        assertEquals(listOf("a"), merged.effectiveOwnerUserIds())
        assertEquals("Backup name", merged.name)
    }

    // P2-8: ledger restore respects an owed reduction —
    // the backup max must not resurrect the reduced day,
    // and the reduce marker survives.
    @Test
    fun backupLedger_reduceMarkerPreserved() {
        val g = group(members = listOf(member("a", lifetime = 10L)))
        GroupRepository.upsertGroupLocally(context, g)
        prefs().edit()
            .putString(
                "group_daily_ledger_json",
                """{"a":{"${g.id}":{"$todayKey":3}}}"""
            )
            .putStringSet(
                "pending_history_reduce_ids",
                setOf("${g.id}|a|$todayKey|3")
            )
            .commit()
        GroupRepository.restoreGroupDailyLedgerFromBackup(
            context, "a",
            mapOf(g.id to mapOf(todayKey to 500L))
        )
        assertEquals(
            3L,
            GroupRepository.readGroupDailyLedgerForGroup(
                context, g.id, "a"
            )[todayKey]
        )
        assertTrue(
            "${g.id}|a|$todayKey|3" in prefs().getStringSet(
                "pending_history_reduce_ids", emptySet()
            ).orEmpty()
        )
    }

    // P3-4: kept notices are per-account; consuming or
    // manually clearing one never touches another's.
    @Test
    fun keptNotice_perAccount() {
        val now = System.currentTimeMillis()
        assertEquals(
            PendingInviteSaveResult.SAVED,
            PendingInviteStore.save(context, "AAA234", "userA", now)
        )
        assertEquals(
            PendingInviteSaveResult.KEPT_OTHER_ACCOUNT,
            PendingInviteStore.save(context, "BBB234", "userB", now)
        )
        assertEquals(
            PendingInviteSaveResult.KEPT_OTHER_ACCOUNT,
            PendingInviteStore.save(context, "CCC234", "userC", now)
        )
        // Manual join by B resolves only B's notice.
        PendingInviteStore.clearKeptInviteNotice(
            context, "BBB234", "userB"
        )
        assertNull(
            PendingInviteStore.consumeKeptInviteNotice(
                context, "userB", now
            )
        )
        assertEquals(
            "CCC234",
            PendingInviteStore.consumeKeptInviteNotice(
                context, "userC", now
            )
        )
        assertNull(
            PendingInviteStore.consumeKeptInviteNotice(
                context, "userA", now
            )
        )
    }

    // P3-3: sharing a group with no local copy (left /
    // deleted / stale snapshot) is blocked; an invalid
    // legacy code still reports invalid first.
    @Test
    fun share_blockedNotMemberAndInvalidCode() = runBlocking {
        // Signed in as "a" but no local copy yet: not a member.
        TestAuthSeed.signIn()
        assertEquals(
            ShareInviteOutcome.BlockedNotMember,
            GroupRepository.launchMergedWhatsAppInvite(
                context, group(), "a"
            )
        )
        // Member with a local copy: the invalid code blocks.
        GroupRepository.upsertGroupLocally(
            context, group(inviteCode = "ABC2")
        )
        assertEquals(
            ShareInviteOutcome.BlockedInvalidCode,
            GroupRepository.launchMergedWhatsAppInvite(
                context, group(inviteCode = "ABC2"), "a"
            )
        )
    }

    // P3-5: cloud-groups read truncation sentinel.
    @Test
    fun cloudGroupsRead_truncationSentinel() {
        assertFalse(GroupRepository.cloudGroupsReadTruncated(5))
        assertFalse(
            GroupRepository.cloudGroupsReadTruncated(
                GroupRepository.CLOUD_GROUPS_READ_LIMIT - 1
            )
        )
        assertTrue(
            GroupRepository.cloudGroupsReadTruncated(
                GroupRepository.CLOUD_GROUPS_READ_LIMIT
            )
        )
    }

    // P3-9: other-account pending exclusion expires after
    // 7 days from first sighting; own pending never does.
    @Test
    fun top3OtherPending_expiry() {
        val groupId = "grp_r14b"
        prefs().edit()
            .putStringSet(
                "pending_mirror_sync_ids", setOf("$groupId|other")
            )
            .commit()
        val t0 = 1_700_000_000_000L
        assertTrue(
            groupId in GroupRepository.top3ExcludedPendingGroupIds(
                context, "a", t0
            )
        )
        assertTrue(
            groupId in GroupRepository.top3ExcludedPendingGroupIds(
                context, "a",
                t0 + GroupRepository.TOP3_OTHER_PENDING_EXPIRY_MS
            )
        )
        assertFalse(
            groupId in GroupRepository.top3ExcludedPendingGroupIds(
                context, "a",
                t0 + GroupRepository.TOP3_OTHER_PENDING_EXPIRY_MS + 1L
            )
        )
        // Own pending: still excluded at any age.
        prefs().edit()
            .putStringSet(
                "pending_mirror_sync_ids", setOf("$groupId|a")
            )
            .commit()
        assertTrue(
            groupId in GroupRepository.top3ExcludedPendingGroupIds(
                context, "a",
                t0 + GroupRepository.TOP3_OTHER_PENDING_EXPIRY_MS * 4
            )
        )
        assertFalse(
            GroupRepository.top3OtherPendingExpired(0L, t0)
        )
    }

    // P3-9: Locale.US lowercase tie-break is deterministic
    // (Turkish-I names rank the same on every phone), and
    // notification ids are stable per user+group+week and
    // distinct across them.
    @Test
    fun top3_localeTieBreakAndNotificationIds() {
        val ranked = rankClosedWeekTopThreeByMember(
            listOf(
                Triple("u2", "Ibrahim", 100L),
                Triple("u1", "ibrahim", 100L),
                Triple("u3", "Zaid", 100L)
            )
        )
        assertEquals(listOf("u1", "u2", "u3"), ranked.map { it.first })

        val id1 = GroupWeeklyTop3Worker.top3NotificationIdFor(
            context, "grp_1", "2026-W50", "a"
        )
        assertEquals(
            id1,
            GroupWeeklyTop3Worker.top3NotificationIdFor(
                context, "grp_1", "2026-W50", "a"
            )
        )
        assertTrue(
            id1 != GroupWeeklyTop3Worker.top3NotificationIdFor(
                context, "grp_1", "2026-W51", "a"
            )
        )
        assertTrue(
            id1 != GroupWeeklyTop3Worker.top3NotificationIdFor(
                context, "grp_1", "2026-W50", "b"
            )
        )
        assertTrue(
            id1 != GroupWeeklyTop3Worker.top3NotificationIdFor(
                context, "grp_2", "2026-W50", "a"
            )
        )
    }

    // P3-8: SyncWorker group-half false outcome retries;
    // success and thrown (classified elsewhere) do not.
    @Test
    fun syncWorker_groupHalfRetry() {
        assertTrue(SyncWorker.shouldRetryGroupHalf(false))
        assertFalse(SyncWorker.shouldRetryGroupHalf(true))
        assertFalse(SyncWorker.shouldRetryGroupHalf(null))
    }

    // P3-6 (period): a stamped local period survives a
    // cloud snapshot that predates it.
    @Test
    fun fieldMerge_periodStamp() {
        val local = group(updatedAtMillis = 9_999L).copy(
            targetPeriodKind = GroupPeriodKind.MONTH
        ).withFieldStamps(600L, GroupFieldStamps.TARGET_PERIOD)
        val remote = group(updatedAtMillis = 500L).copy(
            targetPeriodKind = GroupPeriodKind.WEEK
        )
        val merged = GroupRepository.mergeRemoteAndLocalGroup(local, remote)
        assertEquals(GroupPeriodKind.MONTH, merged.targetPeriodKind)
    }
}
