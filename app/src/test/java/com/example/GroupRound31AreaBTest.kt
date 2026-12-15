package com.example

import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupPeriodKind
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.ui.screens.groupLimitNoticeText
import com.example.ui.screens.groupSlotBadgeText
import com.example.ui.screens.groupSlotCountText
import com.example.ui.screens.periodTargetAmountLabel
import com.example.ui.screens.periodTargetHeading
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import java.time.LocalDate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows

/**
 * Round 31 Area B regression tests.
 * F1) Top 3 tray survived discovered-removal /
 *     deletion paths that call removeGroupLocally
 *     without cancelling, and the single-group
 *     listener merge that drops a removed member.
 *     Cancel now lives inside removeGroupLocally
 *     (every caller) and in the remote merge for
 *     dropped local members.
 * F2) Revocation cap dropped the NEWEST entry:
 *     distinct().take(1000) kept the oldest 1000, so
 *     at the cap a fresh owner-removal never landed
 *     in the list and the member could rejoin.
 *     Append/truncate now evict the oldest
 *     (takeLast semantics) at every point; the
 *     rules owner-remove arm allows the at-cap
 *     eviction (DEPLOY PENDING).
 * F3) Backup merge dropped local revocations
 *     (backup.copy carried the stale list).
 * F4) Malformed pending entries (blank group id /
 *     unparseable shape) woke SyncWorker forever
 *     while refresh skipped/failed them without
 *     clearing. The wake gate ignores them and
 *     refresh prunes them; legacy bare forms stay.
 * F5) Pending WEEK period retry fetched the cloud
 *     group before the denied-backoff check. The
 *     due check now runs first (arm wiring is
 *     trace-reviewed; the fetch needs a signed-in
 *     Firestore session the harness cannot seed).
 * F6) Slot/limit labels contradicted state at 6+
 *     groups; create-dialog target labels always
 *     said Weekly. Pure label helpers pinned here.
 * F7) Future clock stranded a pending create: the
 *     rules reject stamps >10min past server time,
 *     so after correction every retry denied until
 *     real time caught up. A denied create with
 *     future stamps re-stamps to now and retries
 *     (pure re-stamp pinned here; the transaction
 *     arm is trace-reviewed).
 * Written, not run (per task instruction).
 */
@RunWith(RobolectricTestRunner::class)
class GroupRound31AreaBTest {

    private lateinit var context: Context
    private val todayKey: String = LocalDate.now().toString()
    private val weekKey: String =
        GroupLogic.currentIsoWeekKey(LocalDate.now())

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        if (FirebaseApp.getApps(context).isEmpty()) {
            FirebaseApp.initializeApp(context)
        }
        FirebaseAuth.getInstance().signOut()
        GroupRepository.resetForTest(context)
        context.getSharedPreferences(
            "one_crore_group_top3_prefs", Context.MODE_PRIVATE
        ).edit().clear().commit()
        Shadows.shadowOf(notificationManager()).cancelAll()
    }

    @After
    fun tearDown() {
        GroupRepository.resetForTest(context)
    }

    private fun member(
        userId: String,
        updatedAtMillis: Long = 100L,
        joinedAtMillis: Long = 0L
    ) = GroupMemberProgress(
        userId = userId,
        displayName = userId,
        todayCount = 0L,
        todayDateKey = todayKey,
        lifetimeTotalCount = 0L,
        weeklyCount = 0L,
        weeklyDateKey = weekKey,
        updatedAtMillis = updatedAtMillis,
        joinedAtMillis = joinedAtMillis
    )

    private fun group(
        members: List<GroupMemberProgress> =
            listOf(member("x"), member("y")),
        removedUserIds: List<String> = emptyList(),
        createdAtMillis: Long = 1_700_000_000_000L,
        updatedAtMillis: Long = 1_700_000_100_000L
    ) = GroupItem(
        id = "grp_r31b",
        name = "Halqa",
        inviteCode = "ABC234",
        type = GroupType.MAIN_DUROOD,
        creatorUserId = "x",
        ownerUserIds = listOf("x"),
        members = members,
        serverTotalCount = 0L,
        createdAtMillis = createdAtMillis,
        updatedAtMillis = updatedAtMillis,
        weeklyTargetCount = 115_000L,
        removedUserIds = removedUserIds
    )

    private fun notificationManager(): NotificationManager =
        context.getSystemService(
            Context.NOTIFICATION_SERVICE
        ) as NotificationManager

    private fun postTop3(userId: String, id: Int, text: String) {
        context.getSharedPreferences(
            "one_crore_group_top3_prefs", Context.MODE_PRIVATE
        ).edit().putInt(
            "group_top3_notification_id_${userId}_grp_r31b_2026-W50",
            id
        ).commit()
        notificationManager().notify(
            id,
            NotificationCompat.Builder(context, "test")
                .setContentTitle("1 Crore")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .build()
        )
    }

    private fun remainingTexts(): Set<String> =
        Shadows.shadowOf(notificationManager())
            .allNotifications.mapNotNull {
                it.extras
                    ?.getCharSequence(
                        android.app.Notification.EXTRA_TEXT
                    )?.toString()
            }.toSet()

    // F1) Discovered removal through removeGroupLocally
    // (the join-Missing / listener doc-gone /
    // pending-delete leave shape) retracts only the
    // removed user+group tray item.
    @Test
    fun removeGroupLocally_cancelsTrayForRemovedUserOnly() {
        GroupRepository.upsertGroupLocally(context, group())
        postTop3("x", 0x60000011, "x top3")
        postTop3("y", 0x60000012, "y top3")

        GroupRepository.removeGroupLocally(context, "grp_r31b", "x")

        assertEquals(setOf("y top3"), remainingTexts())
    }

    // F1) The single-group listener / refresh merge
    // discovering a cloud removal (remote roster no
    // longer lists the local member) retracts that
    // member's tray item; a still-member's stays.
    @Test
    fun remoteMergeDroppedMember_cancelsTray() {
        GroupRepository.upsertGroupLocally(context, group())
        postTop3("x", 0x60000021, "x top3")
        postTop3("y", 0x60000022, "y top3")

        val remote = group(
            members = listOf(member("x")),
            updatedAtMillis = 1_700_000_200_000L
        )
        GroupRepository.upsertRemoteGroupLocally(context, remote)

        assertEquals(setOf("x top3"), remainingTexts())
        assertEquals(
            listOf("x"),
            GroupRepository.getGroupById(context, "grp_r31b")
                ?.members?.map { it.userId }
        )
    }

    // F2) At the cap the newest revocation survives
    // and the oldest evicts; size stays 1000.
    @Test
    fun revocationCap_newestSurvivesOldestEvicts() {
        val existing = (0 until 1000).map { "old_$it" }
        val appended = GroupRepository.appendedRemovedUserIds(
            existing, "new_target"
        )
        assertEquals(1000, appended.size)
        assertTrue("new_target" in appended)
        assertFalse("old_0" in appended)
        assertEquals("old_1", appended.first())
        assertEquals("new_target", appended.last())

        // Re-removing an already-listed uid moves it
        // to the newest tail instead of duplicating.
        val reRemoved = GroupRepository.appendedRemovedUserIds(
            existing, "old_0"
        )
        assertEquals(1000, reRemoved.size)
        assertEquals("old_0", reRemoved.last())
        assertEquals(1, reRemoved.count { it == "old_0" })

        // Truncation keeps the tail; dedupe keeps the
        // last occurrence's position.
        val capped = GroupRepository.cappedRemovedUserIds(
            listOf("a", "b", "a") + (0 until 1000).map { "u_$it" }
        )
        assertEquals(1000, capped.size)
        assertFalse("b" in capped)
        assertEquals("u_999", capped.last())
    }

    // F2) Every truncation point agrees: the Firestore
    // map, the cloud parse and the local/backup JSON
    // round-trip all keep the newest 1000.
    @Test
    fun revocationCap_allTruncationPointsKeepNewest() {
        val ids = (0..1000).map { "rev_$it" } // 1001 entries
        val g = group(removedUserIds = ids)

        @Suppress("UNCHECKED_CAST")
        val mapIds = GroupRepository.groupFirestoreMapForTest(g)[
            "removedUserIds"
        ] as List<String>
        assertEquals(1000, mapIds.size)
        assertFalse("rev_0" in mapIds)
        assertEquals("rev_1000", mapIds.last())

        val parsed = GroupRepository.parseFirestoreGroupDocForTest(
            g.id,
            GroupRepository.groupFirestoreMapForTest(g) +
                ("removedUserIds" to ids)
        )
        assertEquals(1000, parsed?.removedUserIds?.size)
        assertFalse("rev_0" in parsed!!.removedUserIds)
        assertEquals("rev_1000", parsed.removedUserIds.last())

        val decoded = GroupRepository.decodeGroupFromBackup(
            GroupRepository.encodeGroupForBackup(g)
        )
        assertEquals(1000, decoded?.removedUserIds?.size)
        assertFalse("rev_0" in decoded!!.removedUserIds)
        assertEquals("rev_1000", decoded.removedUserIds.last())
    }

    // F3) Local revocations survive a backup restore;
    // a merged member is never also revoked; without
    // a local copy the backup list stands (minus
    // members).
    @Test
    fun backupMerge_localRevocationsSurvive() {
        val local = group(
            removedUserIds = listOf("revoked_after_backup", "y")
        )
        val backup = group(
            removedUserIds = listOf("stale_backup_entry"),
            updatedAtMillis = 1_700_000_300_000L
        )
        val merged = GroupRepository.mergeBackupGroup(
            local, backup, pendingRemovedUserIds = emptySet()
        )
        // "y" is a merged member: disjoint invariant.
        assertEquals(
            listOf("revoked_after_backup"),
            merged.removedUserIds
        )

        val noLocal = GroupRepository.mergeBackupGroup(
            null,
            group(removedUserIds = listOf("gone", "y")),
            pendingRemovedUserIds = emptySet()
        )
        assertEquals(listOf("gone"), noLocal.removedUserIds)

        // A pending-removed target is not a merged
        // member, so their local revocation survives.
        val pending = GroupRepository.mergeBackupGroup(
            group(removedUserIds = listOf("y")),
            group(),
            pendingRemovedUserIds = setOf("y")
        )
        assertEquals(listOf("y"), pending.removedUserIds)
        assertEquals(
            listOf("x"), pending.members.map { it.userId }
        )
    }

    // F4) Malformed shapes per set; legacy bare forms
    // are NOT malformed.
    @Test
    fun malformedPendingEntry_shapes() {
        fun malformed(key: String, entry: String) =
            GroupRepository.isMalformedPendingEntry(key, entry)

        // Invite-delete "code|groupId|userId".
        val inviteDelete = "pending_invite_delete_ids"
        assertTrue(malformed(inviteDelete, "ABC234"))
        assertTrue(malformed(inviteDelete, ""))
        assertTrue(malformed(inviteDelete, "ABC234|"))
        assertTrue(malformed(inviteDelete, "|grp_r31b|x"))
        assertTrue(malformed(inviteDelete, "abc234|grp_r31b|x"))
        assertTrue(malformed(inviteDelete, "ABC234|grp_r31b|x|extra"))
        assertFalse(malformed(inviteDelete, "ABC234|grp_r31b"))
        assertFalse(malformed(inviteDelete, "ABC234|grp_r31b|"))
        assertFalse(malformed(inviteDelete, "ABC234|grp_r31b|x"))

        // Invite-publish / join / create etc:
        // "groupId" / "groupId|userId".
        // (Pending-leave moved out in Round 32 Area B
        // F2: "groupId|" is malformed there — see
        // GroupRound32AreaBTest.)
        for (key in listOf(
            "pending_invite_publish_ids",
            "pending_join_sync_ids",
            "pending_create_sync_ids",
            "pending_delete_sync_ids",
            "pending_rename_sync_ids",
            "pending_weekly_target_sync_ids",
            "pending_target_period_sync_ids",
            "pending_owner_sync_ids",
            "pending_mirror_sync_ids",
            "dirty_group_sync_ids"
        )) {
            assertTrue(key, malformed(key, ""))
            assertTrue(key, malformed(key, "|x"))
            assertTrue(key, malformed(key, "grp_r31b|x|extra"))
            assertTrue(key, malformed(key, "bad id|x"))
            assertFalse(key, malformed(key, "grp_r31b"))
            assertFalse(key, malformed(key, "grp_r31b|"))
            assertFalse(key, malformed(key, "grp_r31b|x"))
        }

        // Pending-leave (Round 32 Area B F2): pure bare
        // and keyed stay valid; blank-uid separator
        // forms are malformed (never resolvable).
        val leave = "pending_leave_sync_ids"
        assertFalse(malformed(leave, "grp_r31b"))
        assertFalse(malformed(leave, "grp_r31b|x"))
        assertTrue(malformed(leave, "grp_r31b|"))
        assertTrue(malformed(leave, "grp_r31b| "))

        // Owner-remove "groupId|targetUid|actorUid".
        val ownerRemove = "pending_owner_remove_sync_ids"
        assertTrue(malformed(ownerRemove, ""))
        assertTrue(malformed(ownerRemove, "|y|x"))
        assertTrue(malformed(ownerRemove, "grp_r31b|"))
        assertTrue(malformed(ownerRemove, "grp_r31b||x"))
        assertTrue(malformed(ownerRemove, "grp_r31b|y|x|extra"))
        assertFalse(malformed(ownerRemove, "grp_r31b"))
        assertFalse(malformed(ownerRemove, "grp_r31b|y"))
        assertFalse(malformed(ownerRemove, "grp_r31b|y|"))
        assertFalse(malformed(ownerRemove, "grp_r31b|y|x"))

        // History-reduce "groupId|userId|dateKey|target".
        val reduce = "pending_history_reduce_ids"
        assertTrue(malformed(reduce, "grp_r31b|x"))
        assertTrue(malformed(reduce, "grp_r31b|x|2026-13-01|5"))
        // Round 38 Area B F2 supersedes: parsed-valid
        // non-canonical targets are NOT malformed —
        // the reader/clear accept them, and pruning
        // them deleted an explicit reduction before
        // the mirror. They canonicalize instead.
        assertFalse(malformed(reduce, "grp_r31b|x|2026-12-01|-5"))
        assertFalse(malformed(reduce, "grp_r31b|x|2026-12-01|007"))
        assertFalse(malformed(reduce, "grp_r31b|x|2026-12-01|7"))
    }

    // F4) Malformed entries neither wake the worker
    // (keyed or no-account gate) nor survive the
    // refresh prune; valid entries are unaffected.
    @Test
    fun malformedPending_neitherWakesNorSurvivesPrune() {
        GroupRepository.upsertGroupLocally(context, group())
        GroupRepository.restoreGroupStoreSnapshot(
            context,
            GroupRepository.snapshotGroupStore(context) + mapOf(
                "pending_invite_delete_ids" to
                    setOf("ABC234", "", "ABC234|grp_r31b|x"),
                "pending_invite_publish_ids" to
                    setOf("", "|x", "grp_r31b|x"),
                "pending_join_sync_ids" to setOf(""),
                "pending_leave_sync_ids" to setOf(""),
                "dirty_group_sync_ids" to setOf("")
            )
        )
        // Only the two valid keyed entries can wake x;
        // nobody else wakes at all.
        assertTrue(GroupRepository.hasPendingGroupOps(context, "x"))
        assertFalse(GroupRepository.hasPendingGroupOps(context, "y"))
        assertFalse(GroupRepository.hasPendingGroupOps(context, "z"))

        GroupRepository.pruneMalformedPendingEntries(context)

        val store = GroupRepository.snapshotGroupStore(context)
        assertEquals(
            setOf("ABC234|grp_r31b|x"),
            store["pending_invite_delete_ids"]
        )
        assertEquals(
            setOf("grp_r31b|x"),
            store["pending_invite_publish_ids"]
        )
        assertEquals(
            emptySet<String>(), store["pending_join_sync_ids"]
        )
        assertEquals(
            emptySet<String>(), store["pending_leave_sync_ids"]
        )
        assertEquals(
            emptySet<String>(), store["dirty_group_sync_ids"]
        )

        // Malformed-only store: no wake on either gate.
        GroupRepository.resetForTest(context)
        GroupRepository.restoreGroupStoreSnapshot(
            context,
            GroupRepository.snapshotGroupStore(context) + mapOf(
                "pending_invite_delete_ids" to setOf("ABC234", ""),
                "pending_invite_publish_ids" to setOf("", "|x"),
                "pending_join_sync_ids" to setOf(""),
                "pending_leave_sync_ids" to setOf(""),
                "dirty_group_sync_ids" to setOf("")
            )
        )
        assertFalse(GroupRepository.hasPendingGroupOps(context, "x"))
        assertFalse(GroupRepository.hasPendingGroupOps(context, null))
    }

    // F6) Slot/limit labels honest at 6+; period
    // target labels follow the selected period.
    @Test
    fun uiLabels_honestCountsAndPeriod() {
        assertEquals("3 of 5 group slots used", groupSlotCountText(3))
        assertEquals("5 of 5 group slots used", groupSlotCountText(5))
        assertEquals("6 groups (max 5)", groupSlotCountText(6))
        assertEquals("3 / 5", groupSlotBadgeText(3))
        assertEquals("6 groups (max 5)", groupSlotBadgeText(6))
        assertEquals(
            "You are in 5 groups (max 5). Open a group " +
                "and tap Leave Group to free a slot.",
            groupLimitNoticeText(5)
        )
        assertEquals(
            "You are in 7 groups (max 5). Open a group " +
                "and tap Leave Group to free a slot.",
            groupLimitNoticeText(7)
        )
        assertEquals(
            "WEEKLY TARGET",
            periodTargetHeading(GroupPeriodKind.WEEK)
        )
        assertEquals(
            "MONTHLY TARGET",
            periodTargetHeading(GroupPeriodKind.MONTH)
        )
        assertEquals(
            "CUSTOM TARGET",
            periodTargetHeading(GroupPeriodKind.CUSTOM)
        )
        assertEquals(
            "Weekly target amount",
            periodTargetAmountLabel(GroupPeriodKind.WEEK)
        )
        assertEquals(
            "Monthly target amount",
            periodTargetAmountLabel(GroupPeriodKind.MONTH)
        )
        assertEquals(
            "Custom target amount",
            periodTargetAmountLabel(GroupPeriodKind.CUSTOM)
        )
    }

    // F7) A future-stamped pending create re-stamps
    // to now on retry; stamps inside the rules
    // window (and normal past stamps) stand.
    @Test
    fun futureCreate_restampsOnRetry() {
        val now = 1_700_000_000_000L
        val future = now + 86_400_000L // clock a day ahead
        val g = group(
            members = listOf(
                member(
                    "x",
                    updatedAtMillis = future,
                    joinedAtMillis = future
                )
            ),
            createdAtMillis = future,
            updatedAtMillis = future
        ).copy(
            fieldUpdatedAtMillis = mapOf("name" to future)
        )

        val restamped = GroupRepository.restampedFutureCreateGroup(
            g, now
        )
        assertEquals(now, restamped.createdAtMillis)
        assertEquals(now, restamped.updatedAtMillis)
        assertEquals(now, restamped.members[0].updatedAtMillis)
        assertEquals(now, restamped.members[0].joinedAtMillis)
        assertEquals(now, restamped.fieldUpdatedAtMillis["name"])

        // Inside the 10-minute window: untouched.
        val nearFuture = group(
            createdAtMillis = now + 300_000L,
            updatedAtMillis = now + 300_000L
        )
        assertEquals(
            nearFuture,
            GroupRepository.restampedFutureCreateGroup(
                nearFuture, now
            )
        )

        // Normal past stamps: untouched (landed groups
        // are never re-stamped by this path).
        val past = group()
        assertEquals(
            past,
            GroupRepository.restampedFutureCreateGroup(past, now)
        )
    }
}
