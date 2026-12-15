package com.example

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import com.example.groups.GroupCelebrationStore
import com.example.groups.GroupFieldStamps
import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.groups.PendingInviteSaveResult
import com.example.groups.PendingInviteStore
import com.example.notifications.GroupWeeklyTop3Worker
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import java.time.LocalDate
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
 * Round 34 Area B regression tests.
 * F1) Corrupt-typed SharedPreferences crashed Area B
 *     (celebration seen-set, pending-op ledger sets,
 *     registry JSON, pending invite peeked on cold
 *     start in MainActivity.onCreate, Top 3 fired /
 *     notification-id). Every Area B read now goes
 *     through the preserving safeGet* variants: a
 *     lossless raw recovery where possible (set as
 *     one String, Long as Int / numeric String), and
 *     otherwise the raw value preserved verbatim
 *     aside under "<key>#corrupt_raw" so the next
 *     read-modify-write cannot silently overwrite
 *     owed state. The registry's corrupt raw feeds
 *     its existing preserved-entries mechanism; a
 *     present-but-corrupt keyed pending value never
 *     falls back to another account's legacy value.
 * F2) Leave / owner-remove / clear-removed stamped
 *     max(now, stamp + 1) and passed that stamp as
 *     the removal transaction's nowMillis, so a
 *     future local stamp denied the first cloud
 *     removal — and loop-blocked account deletion
 *     (requireCloudLeave has no pending fallback).
 *     All three now compose the Round 33 treatment:
 *     healedFutureGroupStamps + tapResolvedNowMillis
 *     (healedGroupForRemovalWrite), with the
 *     transaction's requested now bounded against
 *     the real clock. The transactions themselves
 *     need a signed-in Firestore session; the stamp
 *     composition they and the delete path use is
 *     pinned here.
 * Written, not run (per task instruction).
 */
@RunWith(RobolectricTestRunner::class)
class GroupRound34AreaBTest {

    private lateinit var context: Context
    private val todayKey: String = LocalDate.now().toString()
    private val weekKey: String =
        GroupLogic.currentIsoWeekKey(LocalDate.now())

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
    private val top3Prefs: SharedPreferences
        get() = context.getSharedPreferences(
            "one_crore_group_top3_prefs", Context.MODE_PRIVATE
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
        top3Prefs.edit().clear().commit()
    }

    @After
    fun tearDown() {
        GroupRepository.resetForTest(context)
        GroupCelebrationStore.resetForTest(context)
        invitePrefs.edit().clear().commit()
        top3Prefs.edit().clear().commit()
    }

    private fun member(
        userId: String,
        todayCount: Long = 0L
    ) = GroupMemberProgress(
        userId = userId,
        displayName = userId,
        todayCount = todayCount,
        todayDateKey = todayKey,
        lifetimeTotalCount = todayCount,
        weeklyCount = todayCount,
        weeklyDateKey = weekKey,
        updatedAtMillis = 100L,
        joinedAtMillis = 0L
    )

    private fun group(
        id: String = "grp_r34b",
        updatedAtMillis: Long = 1_700_000_100_000L,
        fieldUpdatedAtMillis: Map<String, Long> = emptyMap(),
        members: List<GroupMemberProgress> =
            listOf(member("x"), member("y"))
    ) = GroupItem(
        id = id,
        name = "Halqa",
        inviteCode = "ABC234",
        type = GroupType.MAIN_DUROOD,
        creatorUserId = "x",
        ownerUserIds = listOf("x"),
        members = members,
        serverTotalCount = 0L,
        createdAtMillis = 1_700_000_000_000L,
        updatedAtMillis = updatedAtMillis,
        weeklyTargetCount = 100L,
        fieldUpdatedAtMillis = fieldUpdatedAtMillis
    )

    // F1) Celebration seen-set: corrupt reads empty,
    // the next markSeen write keeps the raw aside.
    @Test
    fun corruptSeenSet_noCrash_rawPreservedAside() {
        celebrationPrefs.edit()
            .putInt("seen_celebrations_userA", 42).commit()
        assertTrue(
            GroupCelebrationStore
                .getSeenIds(context, "userA").isEmpty()
        )
        GroupCelebrationStore.markSeen(
            context, "userA", "grp1|2026-W50|complete"
        )
        assertTrue(
            "grp1|2026-W50|complete" in
                GroupCelebrationStore
                    .getSeenIds(context, "userA")
        )
        assertEquals(
            "42",
            celebrationPrefs.getString(
                "seen_celebrations_userA#corrupt_raw", null
            )
        )
    }

    @Test
    fun corruptWeekSnapshot_noCrash_thenWritesClean() {
        celebrationPrefs.edit()
            .putInt("week_snapshot_userA_grp1", 7).commit()
        assertNull(
            GroupCelebrationStore
                .readWeekSnapshot(context, "userA", "grp1")
        )
        GroupCelebrationStore.writeWeekSnapshot(
            context, "userA", "grp1", weekKey, 55L, 123_000L
        )
        assertEquals(
            Triple(weekKey, 55L, 123_000L),
            GroupCelebrationStore
                .readWeekSnapshot(context, "userA", "grp1")
        )
        assertEquals(
            "7",
            celebrationPrefs.getString(
                "week_snapshot_userA_grp1#corrupt_raw", null
            )
        )
    }

    // F1) Pending-op ledger: a set stored as one
    // String recovers its owed entry; an unrecoverable
    // set is preserved aside before the next mark
    // rewrites the key.
    @Test
    fun pendingSetAsString_recoversOwedEntry() {
        groupPrefs.edit()
            .putString("dirty_group_sync_ids", "grp1|userA")
            .commit()
        assertEquals(
            setOf("grp1"),
            GroupRepository.getDirtyGroupSyncIds(
                context, "userA"
            )
        )
    }

    @Test
    fun pendingSetCorrupt_markWritePreservesRawAside() {
        groupPrefs.edit()
            .putInt("dirty_group_sync_ids", 7).commit()
        assertTrue(
            GroupRepository.getDirtyGroupSyncIds(
                context, "userA"
            ).isEmpty()
        )
        GroupRepository.markGroupDirtyForSync(
            context, "grp2", "userA"
        )
        assertEquals(
            setOf("grp2"),
            GroupRepository.getDirtyGroupSyncIds(
                context, "userA"
            )
        )
        assertEquals(
            "7",
            groupPrefs.getString(
                "dirty_group_sync_ids#corrupt_raw", null
            )
        )
    }

    // F1) Registry: corrupt-typed raw feeds the
    // preserved-entries mechanism; a later registry
    // write re-emits it instead of overwriting it.
    @Test
    fun corruptTypedRegistry_preservedAcrossWrite() {
        groupPrefs.edit()
            .putInt("groups_registry_json", 7).commit()
        assertTrue(
            GroupRepository.snapshotLocalGroups(context)
                .isEmpty()
        )
        assertTrue(
            groupPrefs.getString(
                "groups_registry_preserved_raw", ""
            ).orEmpty().contains("7")
        )
        val live = group()
        GroupRepository.restoreLocalGroupsSnapshot(
            context, mapOf(live.id to live)
        )
        assertEquals(
            setOf(live.id),
            GroupRepository.snapshotLocalGroups(context).keys
        )
        val registryRaw = groupPrefs.getString(
            "groups_registry_json", ""
        ).orEmpty()
        val preservedRaw = groupPrefs.getString(
            "groups_registry_preserved_raw", ""
        ).orEmpty()
        assertTrue(
            registryRaw.contains("\"7\"") ||
                preservedRaw.contains("7")
        )
    }

    @Test
    fun corruptTypedPreservedStore_notRemovedByWrite() {
        groupPrefs.edit()
            .putInt("groups_registry_preserved_raw", 9)
            .commit()
        val live = group()
        GroupRepository.restoreLocalGroupsSnapshot(
            context, mapOf(live.id to live)
        )
        val registryRaw = groupPrefs.getString(
            "groups_registry_json", ""
        ).orEmpty()
        val preservedRaw = groupPrefs.getString(
            "groups_registry_preserved_raw", ""
        ).orEmpty()
        assertTrue(
            registryRaw.contains("\"9\"") ||
                preservedRaw.contains("9")
        )
        assertEquals(
            setOf(live.id),
            GroupRepository.snapshotLocalGroups(context).keys
        )
    }

    // F1) Daily ledger: corrupt-typed and corrupt-JSON
    // both preserve the raw aside before any rewrite.
    @Test
    fun corruptLedger_preservedAside_seedStillLands() {
        groupPrefs.edit()
            .putInt("group_daily_ledger_json", 5).commit()
        assertTrue(
            GroupRepository.getGroupDailyLedgerSnapshot(
                context, "x"
            ).isEmpty()
        )
        val seeded = group(
            members = listOf(member("x", todayCount = 3L))
        )
        GroupRepository.seedGroupDailyLedgerTodayIfMissing(
            context, seeded.id, seeded, "x", todayKey
        )
        assertEquals(
            3L,
            GroupRepository.getGroupDailyLedgerSnapshot(
                context, "x"
            )[seeded.id]?.get(todayKey)
        )
        assertEquals(
            "5",
            groupPrefs.getString(
                "group_daily_ledger_json#corrupt_raw", null
            )
        )
    }

    @Test
    fun corruptLedgerJson_preservedAside() {
        groupPrefs.edit()
            .putString("group_daily_ledger_json", "{bad")
            .commit()
        assertTrue(
            GroupRepository.getGroupDailyLedgerSnapshot(
                context, "x"
            ).isEmpty()
        )
        assertEquals(
            "{bad",
            groupPrefs.getString(
                "group_daily_ledger_json#corrupt_raw", null
            )
        )
    }

    @Test
    fun corruptScopedSince_readsAsToday() {
        groupPrefs.edit()
            .putInt("group_ledger_scoped_since", 20260101)
            .commit()
        assertEquals(
            todayKey,
            GroupRepository.getLedgerScopedSinceDate(context)
        )
        assertEquals(
            "20260101",
            groupPrefs.getString(
                "group_ledger_scoped_since#corrupt_raw", null
            )
        )
    }

    // F1) Pending-delete aux: present-but-corrupt
    // keyed values never fall back to the legacy bare
    // value; a member set stored as one String
    // recovers that member.
    @Test
    fun corruptPendingDeleteAux_noLegacyFallback() {
        groupPrefs.edit()
            .putInt("pending_delete_kind_grp1|userA", 3)
            .putString("pending_delete_kind_grp1", "leave")
            .putBoolean("pending_delete_invite_grp1|userA", true)
            .putString("pending_delete_invite_grp1", "ABC234")
            .putString(
                "pending_delete_members_grp1|userA", "memberB"
            )
            .putStringSet(
                "pending_delete_members_grp1",
                setOf("legacyMember")
            )
            .commit()
        assertEquals(
            "",
            GroupRepository.readPendingDeleteKind(
                context, "grp1", "userA", allowLegacy = true
            )
        )
        assertEquals(
            "",
            GroupRepository.readPendingDeleteInvite(
                context, "grp1", "userA", allowLegacy = true
            )
        )
        assertEquals(
            listOf("memberB"),
            GroupRepository.readPendingDeleteMembers(
                context, "grp1", "userA", allowLegacy = true
            )
        )
        assertEquals(
            "3",
            groupPrefs.getString(
                "pending_delete_kind_grp1|userA#corrupt_raw",
                null
            )
        )
    }

    @Test
    fun corruptBaseline_noCrash_rawPreserved() {
        groupPrefs.edit()
            .putInt("last_synced_member_grp1|userA", 11)
            .commit()
        assertNull(
            GroupRepository.readLastSyncedMemberForTest(
                context, "grp1", "userA"
            )
        )
        assertEquals(
            "11",
            groupPrefs.getString(
                "last_synced_member_grp1|userA#corrupt_raw",
                null
            )
        )
    }

    // F1) Floating unsynced taps + denied-op backoff:
    // numeric Strings recover; unrecoverable values
    // preserve aside and read as the safe default.
    @Test
    fun corruptFloatingTapsAndBackoff_recoverOrDefault() {
        groupPrefs.edit()
            .putString("group_floating_unsynced_taps", "41")
            .commit()
        assertFalse(
            GroupRepository
                .recordFloatingTapForGroupBatchSync(context)
        )
        assertEquals(
            42L,
            groupPrefs.getLong(
                "group_floating_unsynced_taps", 0L
            )
        )
        groupPrefs.edit()
            .putBoolean("group_floating_unsynced_taps", true)
            .commit()
        assertFalse(
            GroupRepository
                .recordFloatingTapForGroupBatchSync(context)
        )
        assertEquals(
            "true",
            groupPrefs.getString(
                "group_floating_unsynced_taps#corrupt_raw",
                null
            )
        )

        val future = System.currentTimeMillis() + 60_000L
        groupPrefs.edit().putString(
            "pending_op_next_attempt_leave|grp1|userA",
            future.toString()
        ).commit()
        assertFalse(
            GroupRepository.isPendingOpDue(
                context, "leave|grp1|userA"
            )
        )
        groupPrefs.edit().putBoolean(
            "pending_op_next_attempt_leave|grp1|userA", true
        ).commit()
        assertTrue(
            GroupRepository.isPendingOpDue(
                context, "leave|grp1|userA"
            )
        )
    }

    // F1) Pending invite cold-start peek: corrupt code
    // drops without crashing; corrupt stamp re-stamps
    // and returns the owed code; corrupt binding hides
    // (never claims) and keeps the code.
    @Test
    fun corruptPendingInvitePeek_noColdStartCrash() {
        val now = 1_700_000_000_000L
        invitePrefs.edit()
            .putInt("pending_code", 123)
            .putLong("pending_saved_at_millis", now)
            .putString("pending_bound_user_id", "userA")
            .commit()
        assertNull(
            PendingInviteStore.peek(context, "userA", now)
        )

        invitePrefs.edit().clear()
            .putString("pending_code", "ABC234")
            .putBoolean("pending_saved_at_millis", true)
            .putString("pending_bound_user_id", "userA")
            .commit()
        assertEquals(
            "ABC234",
            PendingInviteStore.peek(context, "userA", now)
        )
        assertEquals(
            now,
            invitePrefs.getLong("pending_saved_at_millis", 0L)
        )
        assertEquals(
            "true",
            invitePrefs.getString(
                "pending_saved_at_millis#corrupt_raw", null
            )
        )

        invitePrefs.edit().clear()
            .putString("pending_code", "ABC234")
            .putLong("pending_saved_at_millis", now)
            .putStringSet(
                "pending_bound_user_id", setOf("a", "b")
            )
            .commit()
        assertNull(
            PendingInviteStore.peek(context, "userB", now + 1)
        )
        assertEquals(
            "ABC234",
            invitePrefs.getString("pending_code", null)
        )
    }

    @Test
    fun saveOverUnrecoverableInvite_keptNotClobbered() {
        val now = 1_700_000_000_000L
        invitePrefs.edit()
            .putString("pending_code", "ABC234")
            .putLong("pending_saved_at_millis", now)
            .putStringSet(
                "pending_bound_user_id", setOf("a", "b")
            )
            .commit()
        assertEquals(
            PendingInviteSaveResult.KEPT_OTHER_ACCOUNT,
            PendingInviteStore.save(
                context, "XYZ789", "userB", now + 1
            )
        )
        assertEquals(
            "ABC234",
            invitePrefs.getString("pending_code", null)
        )
        assertEquals(
            "XYZ789",
            PendingInviteStore.consumeKeptInviteNotice(
                context, "userB", now + 2
            )
        )
    }

    @Test
    fun corruptKeptNoticesAndClipboard_noCrash() {
        val now = 1_700_000_000_000L
        invitePrefs.edit()
            .putInt("kept_notice_entries", 4)
            .putInt("dismissed_clipboard_entries", 6)
            .commit()
        assertNull(
            PendingInviteStore.consumeKeptInviteNotice(
                context, "userA", now
            )
        )
        assertFalse(
            PendingInviteStore.isClipboardDismissed(
                context, "ABC234", "userA", now
            )
        )
        PendingInviteStore.markClipboardDismissed(
            context, "ABC234", "userA", now
        )
        assertTrue(
            PendingInviteStore.isClipboardDismissed(
                context, "ABC234", "userA", now + 1
            )
        )
        assertEquals(
            "6",
            invitePrefs.getString(
                "dismissed_clipboard_entries#corrupt_raw",
                null
            )
        )
    }

    // F1) Top 3 notification ids: a corrupt counter
    // never re-allocates an offset a live mapping
    // holds; a mapping stored as a numeric String
    // recovers its id.
    @Test
    fun corruptTop3Counter_neverReallocatesLiveId() {
        top3Prefs.edit()
            .putInt(
                "group_top3_notification_id_a_grpOld_2026-W49",
                0x60000000 + 3
            )
            .putBoolean("group_top3_notification_counter", true)
            .commit()
        assertEquals(
            0x60000000 + 4,
            GroupWeeklyTop3Worker.top3NotificationIdFor(
                context, "grp1", "2026-W50", "a"
            )
        )
        top3Prefs.edit().putString(
            "group_top3_notification_id_a_grp2_2026-W50",
            (0x60000000 + 9).toString()
        ).commit()
        assertEquals(
            0x60000000 + 9,
            GroupWeeklyTop3Worker.top3NotificationIdFor(
                context, "grp2", "2026-W50", "a"
            )
        )
    }

    // F2) Future local stamp: leave / owner-remove /
    // clear-removed stamp composition is bounded and
    // field stamps heal; within-window monotonic +1
    // is preserved.
    @Test
    fun removalWriteStamp_futureLocalStampBounded() {
        val now = 1_700_000_000_000L
        val future = now + 86_400_000L
        val stamped = GroupRepository
            .healedGroupForRemovalWrite(
                group(
                    updatedAtMillis = future,
                    fieldUpdatedAtMillis = mapOf(
                        GroupFieldStamps.NAME to future,
                        GroupFieldStamps.OWNERS to now - 1_000L
                    )
                ),
                now
            )
        assertEquals(now, stamped.updatedAtMillis)
        assertEquals(
            now,
            stamped.fieldUpdatedAtMillis[GroupFieldStamps.NAME]
        )
        assertEquals(
            now - 1_000L,
            stamped.fieldUpdatedAtMillis[GroupFieldStamps.OWNERS]
        )
        // Within-window: monotonic +1, capped at window.
        assertEquals(
            now + 1_001L,
            GroupRepository.healedGroupForRemovalWrite(
                group(updatedAtMillis = now + 1_000L), now
            ).updatedAtMillis
        )
        assertEquals(
            now,
            GroupRepository.healedGroupForRemovalWrite(
                group(updatedAtMillis = now - 5_000L), now
            ).updatedAtMillis
        )
    }

    @Test
    fun boundedGroupWriteNow_futureRequestResolvesToReal() {
        val realNow = 1_700_000_000_000L
        assertEquals(
            realNow,
            GroupRepository.boundedGroupWriteNowMillis(
                realNow + 86_400_000L, realNow
            )
        )
        assertEquals(
            realNow + 1_000L,
            GroupRepository.boundedGroupWriteNowMillis(
                realNow + 1_000L, realNow
            )
        )
        assertEquals(
            realNow - 5_000L,
            GroupRepository.boundedGroupWriteNowMillis(
                realNow - 5_000L, realNow
            )
        )
    }

    // F2) Delete-path leave: the stamp leave passes as
    // the transaction nowMillis is already bounded,
    // and even a future cloud base stamps bounded in
    // the transaction composition — requireCloudLeave
    // proceeds instead of loop-blocking on a denial.
    @Test
    fun deletePathLeaveStamp_transactionStampBounded() {
        val now = 1_700_000_000_000L
        val future = now + 86_400_000L
        val leaveStamp = GroupRepository
            .healedGroupForRemovalWrite(
                group(updatedAtMillis = future), now
            ).updatedAtMillis
        assertTrue(
            leaveStamp <=
                now + GroupRepository.GROUP_STAMP_FUTURE_WINDOW_MILLIS
        )
        val txStamp = GroupRepository
            .healedGroupForRemovalWrite(
                group(updatedAtMillis = future),
                GroupRepository.boundedGroupWriteNowMillis(
                    future, now
                )
            ).updatedAtMillis
        assertEquals(now, txStamp)
        // Clear-removed reflect composition: healed
        // local max the bounded cleared stamp.
        val healedLocal = GroupRepository
            .healedFutureGroupStamps(
                group(updatedAtMillis = future), now
            )
        assertEquals(
            now,
            maxOf(healedLocal.updatedAtMillis, txStamp)
        )
    }
}
