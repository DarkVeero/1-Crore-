package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.ui.screens.clearRemovedToastMessage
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
 * Round 30 Area B regression tests.
 * F1) Wake-gate residual: legacy bare dirty / create /
 *     delete entries and the legacy actor-less
 *     owner-remove entry counted as pending work for
 *     EVERY account, while refresh rightly skips (and
 *     never clears) them under an account that could
 *     not own them — SyncWorker woke every 15 minutes
 *     into a full cloud-read refresh forever under the
 *     wrong account (50k/day quota). The wake gate now
 *     carries the refresh plausibility gates (the
 *     Round 17 join / Round 29 owner-write+mirror
 *     pattern): bare create wakes only the local
 *     creator, bare delete only a local owner or sole
 *     member, actor-less owner-remove only a local
 *     owner, bare dirty only a local member; keyed /
 *     actor-keyed entries still wake only their owner
 *     (demoted actors included, so refresh can classify
 *     and clear them). No entry is cleared by the gate;
 *     the owner's return wakes and replays. The
 *     refresh arms need a signed-in Firestore session
 *     the harness cannot seed, so the pure gate truth
 *     tables + hasPendingGroupOps behaviour are pinned
 *     here and the arm wiring is trace-reviewed.
 * F2) Clear-removed toast posted unconditionally after
 *     the await: a sign-out/switch during it posted the
 *     old account's result over the next session. The
 *     tap now captures the actor and rechecks after the
 *     await (adjust-status pattern); the pure message
 *     decision is pinned here, the mid-await switch
 *     itself cannot be seeded without a Firebase auth
 *     seed (signed-out is the harness default).
 * Written, not run (per task instruction).
 */
@RunWith(RobolectricTestRunner::class)
class GroupRound30AreaBTest {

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
        // Signed-out is the harness default (F2 fence).
        FirebaseAuth.getInstance().signOut()
        GroupRepository.resetForTest(context)
    }

    @After
    fun tearDown() {
        GroupRepository.resetForTest(context)
    }

    private fun member(userId: String) = GroupMemberProgress(
        userId = userId,
        displayName = userId,
        todayCount = 0L,
        todayDateKey = todayKey,
        lifetimeTotalCount = 0L,
        weeklyCount = 0L,
        weeklyDateKey = weekKey,
        updatedAtMillis = 100L,
        joinedAtMillis = 0L
    )

    // x created and owns the group, w is a co-owner,
    // y is a plain member, z is not a member at all.
    private fun group() = GroupItem(
        id = "grp_r30b",
        name = "Halqa",
        inviteCode = "ABC234",
        type = GroupType.MAIN_DUROOD,
        creatorUserId = "x",
        ownerUserIds = listOf("x", "w"),
        members = listOf(member("x"), member("w"), member("y")),
        serverTotalCount = 0L,
        createdAtMillis = 1_700_000_000_000L,
        updatedAtMillis = 100L,
        weeklyTargetCount = 115_000L
    )

    // s is the sole member; the stored owner departed.
    private fun soleGroup() = GroupItem(
        id = "grp_r30b_sole",
        name = "Solo",
        inviteCode = "XYZ789",
        type = GroupType.MAIN_DUROOD,
        creatorUserId = "s",
        ownerUserIds = listOf("departed"),
        members = listOf(member("s")),
        serverTotalCount = 0L,
        createdAtMillis = 1_700_000_000_000L,
        updatedAtMillis = 100L,
        weeklyTargetCount = 115_000L
    )

    private fun belongs(
        key: String,
        entry: String,
        userId: String
    ): Boolean = GroupRepository.pendingEntryBelongsToUser(
        key, entry, userId
    ) { groupId ->
        when (groupId) {
            "grp_r30b" -> group()
            "grp_r30b_sole" -> soleGroup()
            else -> null
        }
    }

    // F1) Bare create wakes only the local creator —
    // not a co-owner, plain member or outsider; a
    // blank-owner entry is the same bare form; a keyed
    // entry wakes only its owner; no local copy wakes
    // nobody in the background (entry stays owed).
    @Test
    fun bareCreateWake_localCreatorOnly() {
        val key = "pending_create_sync_ids"
        assertTrue(belongs(key, "grp_r30b", "x"))
        assertFalse(belongs(key, "grp_r30b", "w"))
        assertFalse(belongs(key, "grp_r30b", "y"))
        assertFalse(belongs(key, "grp_r30b", "z"))
        assertTrue(belongs(key, "grp_r30b|", "x"))
        assertFalse(belongs(key, "grp_r30b|", "y"))
        assertTrue(belongs(key, "grp_r30b|y", "y"))
        assertFalse(belongs(key, "grp_r30b|y", "x"))
        assertFalse(belongs(key, "grp_gone", "x"))
        assertFalse(belongs(key, "grp_gone", "z"))
        assertTrue(belongs(key, "grp_r30b_sole", "s"))
        assertFalse(belongs(key, "grp_r30b_sole", "x"))
    }

    // F1) Bare delete wakes a local owner (creator or
    // co-owner) or the sole member — never a plain
    // member or outsider; keyed wakes only its actor
    // (refresh classifies a demoted actor and clears);
    // no local copy wakes nobody in the background.
    @Test
    fun bareDeleteWake_localOwnerOrSoleOnly() {
        val key = "pending_delete_sync_ids"
        assertTrue(belongs(key, "grp_r30b", "x"))
        assertTrue(belongs(key, "grp_r30b", "w"))
        assertFalse(belongs(key, "grp_r30b", "y"))
        assertFalse(belongs(key, "grp_r30b", "z"))
        assertTrue(belongs(key, "grp_r30b|", "x"))
        assertFalse(belongs(key, "grp_r30b|", "y"))
        assertTrue(belongs(key, "grp_r30b|y", "y"))
        assertFalse(belongs(key, "grp_r30b|y", "x"))
        assertFalse(belongs(key, "grp_gone", "x"))
        assertFalse(belongs(key, "grp_gone", "z"))
        assertTrue(belongs(key, "grp_r30b_sole", "s"))
        assertFalse(belongs(key, "grp_r30b_sole", "x"))
    }

    // F1) Legacy actor-less owner-remove ("groupId|
    // targetUid", bare "groupId", blank actor) wakes
    // only a local owner — not the target, a plain
    // member or an outsider; an actor-keyed entry wakes
    // only its actor; no local copy wakes nobody.
    @Test
    fun legacyOwnerRemoveWake_localOwnerOnly() {
        val key = "pending_owner_remove_sync_ids"
        assertTrue(belongs(key, "grp_r30b|y", "x"))
        assertTrue(belongs(key, "grp_r30b|y", "w"))
        assertFalse(belongs(key, "grp_r30b|y", "y"))
        assertFalse(belongs(key, "grp_r30b|y", "z"))
        assertTrue(belongs(key, "grp_r30b", "x"))
        assertFalse(belongs(key, "grp_r30b", "y"))
        assertFalse(belongs(key, "grp_r30b", "z"))
        assertTrue(belongs(key, "grp_r30b|y|", "x"))
        assertFalse(belongs(key, "grp_r30b|y|", "z"))
        assertTrue(belongs(key, "grp_r30b|y|x", "x"))
        assertFalse(belongs(key, "grp_r30b|y|x", "w"))
        assertFalse(belongs(key, "grp_r30b|y|x", "y"))
        assertFalse(belongs(key, "grp_gone|y", "x"))
        assertFalse(belongs(key, "grp_gone|y", "z"))
    }

    // F1) Bare dirty wakes only a local member (its
    // plausible tapper); a keyed entry wakes only its
    // owner, even a non-member (their flush clears the
    // keyed entry); no local copy wakes nobody.
    @Test
    fun bareDirtyWake_memberOnly() {
        val key = "dirty_group_sync_ids"
        assertTrue(belongs(key, "grp_r30b", "x"))
        assertTrue(belongs(key, "grp_r30b", "w"))
        assertTrue(belongs(key, "grp_r30b", "y"))
        assertFalse(belongs(key, "grp_r30b", "z"))
        assertTrue(belongs(key, "grp_r30b|", "y"))
        assertFalse(belongs(key, "grp_r30b|", "z"))
        assertTrue(belongs(key, "grp_r30b|z", "z"))
        assertFalse(belongs(key, "grp_r30b|z", "x"))
        assertFalse(belongs(key, "grp_gone", "x"))
        assertFalse(belongs(key, "grp_gone", "z"))
        assertTrue(belongs(key, "grp_r30b_sole", "s"))
        assertFalse(belongs(key, "grp_r30b_sole", "x"))
    }

    private fun seedPending(entries: Map<String, Set<String>>) {
        GroupRepository.upsertGroupLocally(context, group())
        GroupRepository.restoreGroupStoreSnapshot(
            context,
            GroupRepository.snapshotGroupStore(context) + entries
        )
    }

    // F1) End to end: each bare/legacy form alone does
    // not wake the implausible accounts and wakes the
    // plausible owner/member on return; the gate
    // clears nothing (entries byte-identical after).
    @Test
    fun bareForms_hasPendingScopedAndNothingCleared() {
        // Bare dirty: member wakes, outsider does not.
        seedPending(
            mapOf("dirty_group_sync_ids" to setOf("grp_r30b"))
        )
        assertFalse(GroupRepository.hasPendingGroupOps(context, "z"))
        assertTrue(GroupRepository.hasPendingGroupOps(context, "y"))
        assertTrue(GroupRepository.hasPendingGroupOps(context, "x"))
        assertEquals(
            setOf("grp_r30b"),
            GroupRepository.snapshotGroupStore(context)[
                "dirty_group_sync_ids"
            ]
        )

        // Bare create: only the creator wakes.
        GroupRepository.resetForTest(context)
        seedPending(
            mapOf("pending_create_sync_ids" to setOf("grp_r30b"))
        )
        assertFalse(GroupRepository.hasPendingGroupOps(context, "y"))
        assertFalse(GroupRepository.hasPendingGroupOps(context, "z"))
        assertTrue(GroupRepository.hasPendingGroupOps(context, "x"))
        assertEquals(
            setOf("grp_r30b"),
            GroupRepository.snapshotGroupStore(context)[
                "pending_create_sync_ids"
            ]
        )

        // Bare delete: only an owner wakes.
        GroupRepository.resetForTest(context)
        seedPending(
            mapOf("pending_delete_sync_ids" to setOf("grp_r30b"))
        )
        assertFalse(GroupRepository.hasPendingGroupOps(context, "y"))
        assertFalse(GroupRepository.hasPendingGroupOps(context, "z"))
        assertTrue(GroupRepository.hasPendingGroupOps(context, "x"))
        assertEquals(
            setOf("grp_r30b"),
            GroupRepository.snapshotGroupStore(context)[
                "pending_delete_sync_ids"
            ]
        )

        // Legacy actor-less owner-remove: only an owner
        // wakes, never the target or an outsider.
        GroupRepository.resetForTest(context)
        seedPending(
            mapOf(
                "pending_owner_remove_sync_ids" to
                    setOf("grp_r30b|y")
            )
        )
        assertFalse(GroupRepository.hasPendingGroupOps(context, "y"))
        assertFalse(GroupRepository.hasPendingGroupOps(context, "z"))
        assertTrue(GroupRepository.hasPendingGroupOps(context, "x"))
        assertEquals(
            setOf("grp_r30b|y"),
            GroupRepository.snapshotGroupStore(context)[
                "pending_owner_remove_sync_ids"
            ]
        )

        // All four together still never wake the
        // outsider; the no-account gate keeps counting
        // any pending work (unchanged semantics).
        GroupRepository.resetForTest(context)
        seedPending(
            mapOf(
                "dirty_group_sync_ids" to setOf("grp_r30b"),
                "pending_create_sync_ids" to setOf("grp_r30b"),
                "pending_delete_sync_ids" to setOf("grp_r30b"),
                "pending_owner_remove_sync_ids" to
                    setOf("grp_r30b|y")
            )
        )
        assertFalse(GroupRepository.hasPendingGroupOps(context, "z"))
        assertTrue(GroupRepository.hasPendingGroupOps(context, "x"))
        assertTrue(GroupRepository.hasPendingGroupOps(context, null))
    }

    // F1) Keyed forms keep waking only their owner
    // through hasPendingGroupOps (dirty included — the
    // old dirty shortcut bypassed the gate entirely).
    @Test
    fun keyedForms_hasPendingOwnerOnly() {
        seedPending(
            mapOf(
                "dirty_group_sync_ids" to setOf("grp_r30b|z"),
                "pending_create_sync_ids" to setOf("grp_r30b|y"),
                "pending_delete_sync_ids" to setOf("grp_r30b|y"),
                "pending_owner_remove_sync_ids" to
                    setOf("grp_r30b|y|x")
            )
        )
        assertTrue(GroupRepository.hasPendingGroupOps(context, "z"))
        assertTrue(GroupRepository.hasPendingGroupOps(context, "y"))
        assertTrue(GroupRepository.hasPendingGroupOps(context, "x"))
        assertFalse(GroupRepository.hasPendingGroupOps(context, "w"))
    }

    // F2) The toast shows only while the captured actor
    // is still the signed-in account; signed-out (the
    // harness default) already fails the strict fence
    // the screen rechecks after the await.
    @Test
    fun clearRemovedToast_actorRechecked() {
        assertEquals(
            "Removed members can join again with the " +
                "invite link or code.",
            clearRemovedToastMessage(
                cleared = true, actorStillCurrent = true
            )
        )
        assertEquals(
            "Could not update — check internet and try again.",
            clearRemovedToastMessage(
                cleared = false, actorStillCurrent = true
            )
        )
        assertNull(
            clearRemovedToastMessage(
                cleared = true, actorStillCurrent = false
            )
        )
        assertNull(
            clearRemovedToastMessage(
                cleared = false, actorStillCurrent = false
            )
        )
        assertFalse(GroupRepository.actorStillSignedIn("x"))
    }
}
