package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.DuroodRepository
import com.example.data.local.AppDatabase
import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.ui.MainViewModel
import com.example.ui.restoreSuccessMessage
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLooper

/**
 * Round 29 Area B regression tests.
 * F1) Backup restore group half had no actor fence:
 *     restoreGroupsFromBackup /
 *     restoreGroupDailyLedgerFromBackup checked only
 *     deletionBlocked, and the VM checked sign-out
 *     only at restore entry — a sign-out/switch
 *     during the restore IO wrote actor A's registry
 *     groups + dirty/mirror/pending-create (and
 *     ledger) under the signed-out/B session. Both
 *     entries now fence strict actorStillSignedIn
 *     and refuse whole (no partial group writes);
 *     the VM rechecks before the group half and
 *     again before the ledger half, and the success
 *     message reports the partial restore honestly
 *     (personal half landed, group part refused for
 *     the account change). Signed-out is the
 *     Robolectric default, so the real entries are
 *     exercised end to end here: 0 restored, whole
 *     group store byte-identical. Existing
 *     signed-out restore calls in earlier round
 *     tests will need an auth seed when the suite
 *     eventually runs (same note as Rounds 27/28).
 * F2) Legacy bare pending entries were replayed /
 *     cleared under a different account: rename /
 *     weekly-target / target-period / owner retries
 *     skipped only a non-member, so member-not-owner
 *     Y rolled back and cleared (clearLegacy) owner
 *     X's owed intent; the mirror retry ran Y's
 *     mirror and its clear dropped the bare entry,
 *     killing X's owed mirror when Y was not a
 *     member. Bare entries now replay/clear only
 *     for an account that could plausibly own them
 *     (owner-write: local owner; mirror: member —
 *     the create/join/delete/owner-remove/invite
 *     gating pattern), otherwise they stay owed
 *     untouched, values included. The SyncWorker
 *     wake gate carries the same plausibility
 *     checks so Y does not wake forever for X's
 *     entry, while X's return wakes and replays
 *     (single-account upgraded install included).
 *     The refresh arms themselves need a signed-in
 *     Firestore session the harness cannot seed, so
 *     the pure gates + wake behaviour are pinned
 *     here and the arm wiring is trace-reviewed.
 * F3) Adjust-count VM status posted under the next
 *     account: onAdjustMainGroupCount /
 *     onIncrementCustomZikrGroup had no post-await
 *     actor check before statusMessageFlow
 *     (remove-member had one). Both now recheck
 *     after the adjust await and suppress status /
 *     flush / reload under a switched session; the
 *     count itself stays deliberately unfenced
 *     (pinned below: the repository adjust still
 *     lands signed-out with its dirty flag). A
 *     mid-await switch cannot be seeded here (no
 *     Firebase auth seed), so the VM pin is the
 *     signed-out session posting no status, plus
 *     the strict fence truth table.
 * Written, not run (per task instruction).
 */
@RunWith(RobolectricTestRunner::class)
class GroupRound29AreaBTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private val todayKey: String = LocalDate.now().toString()
    private val weekKey: String =
        GroupLogic.currentIsoWeekKey(LocalDate.now())

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        if (FirebaseApp.getApps(context).isEmpty()) {
            FirebaseApp.initializeApp(context)
        }
        // Signed-out is the state under test.
        FirebaseAuth.getInstance().signOut()
        GroupRepository.resetForTest(context)
        db = Room.inMemoryDatabaseBuilder(
            context, AppDatabase::class.java
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        GroupRepository.resetForTest(context)
        db.close()
    }

    private fun member(
        userId: String,
        todayCount: Long = 0L,
        lifetime: Long = 0L
    ) = GroupMemberProgress(
        userId = userId,
        displayName = userId,
        todayCount = todayCount,
        todayDateKey = todayKey,
        lifetimeTotalCount = lifetime,
        weeklyCount = 0L,
        weeklyDateKey = weekKey,
        updatedAtMillis = 100L,
        joinedAtMillis = 0L
    )

    // x owns the group, y is a plain member, z is out.
    private fun group(
        members: List<GroupMemberProgress> = listOf(
            member("x", todayCount = 7L, lifetime = 100L),
            member("y", todayCount = 3L, lifetime = 50L)
        ),
        updatedAtMillis: Long = 100L
    ) = GroupItem(
        id = "grp_r29b",
        name = "Halqa",
        inviteCode = "ABC234",
        type = GroupType.MAIN_DUROOD,
        creatorUserId = "x",
        ownerUserIds = listOf("x"),
        members = members,
        serverTotalCount = members.sumOf { it.lifetimeTotalCount },
        createdAtMillis = 1_700_000_000_000L,
        updatedAtMillis = updatedAtMillis,
        weeklyTargetCount = 115_000L
    )

    // F1) Signed-out restore group half: refused
    // whole — no registry group, no dirty/mirror/
    // pending-create, no ledger day, store identical.
    @Test
    fun restoreGroupHalf_signedOut_noWrites() {
        GroupRepository.upsertGroupLocally(context, group())
        val before = GroupRepository.snapshotGroupStore(context)

        // A newer sole-creator backup that would
        // restore + dirty + mirror + pending-create
        // if the fence let it through.
        val backup = group(
            members = listOf(
                member("x", todayCount = 9L, lifetime = 200L)
            ),
            updatedAtMillis = 900L
        )
        assertEquals(
            -1,
            GroupRepository.restoreGroupsFromBackup(
                context, "x", listOf(backup)
            )
        )
        assertEquals(
            -1,
            GroupRepository.restoreGroupDailyLedgerFromBackup(
                context, "x",
                mapOf("grp_r29b" to mapOf(todayKey to 42L))
            )
        )
        assertEquals(
            before, GroupRepository.snapshotGroupStore(context)
        )
        assertTrue(
            GroupRepository.getDirtyGroupSyncIds(context, "x")
                .isEmpty()
        )
        assertTrue(
            GroupRepository.getPendingMirrorSyncIdsForTest(context)
                .isEmpty()
        )
    }

    // F1) Partial-restore wording: personal records
    // landed, group part refused for the account
    // change — said plainly, with and without some
    // groups already in.
    @Test
    fun restoreMessage_accountChangedPartial() {
        val none = restoreSuccessMessage(
            restoredItems = 5,
            restoredGroups = 0,
            restoredLedgerDays = 0,
            skippedEntries = 0,
            warnings = emptyList(),
            groupRestoreFailed = false,
            groupRestoreAccountChanged = true
        )
        assertTrue(none.contains("Restored 5 records safely"))
        assertTrue(
            none.contains(
                "Part of the group backup was not restored " +
                    "because the account changed"
            )
        )
        val some = restoreSuccessMessage(
            restoredItems = 5,
            restoredGroups = 2,
            restoredLedgerDays = 0,
            skippedEntries = 0,
            warnings = emptyList(),
            groupRestoreFailed = false,
            groupRestoreAccountChanged = true
        )
        assertTrue(some.contains("Includes 2 groups."))
        assertTrue(some.contains("because the account changed"))
        // Unchanged when the group half ran normally.
        val full = restoreSuccessMessage(
            restoredItems = 5,
            restoredGroups = 2,
            restoredLedgerDays = 3,
            skippedEntries = 0,
            warnings = emptyList(),
            groupRestoreFailed = false
        )
        assertFalse(full.contains("account changed"))
    }

    // F2) Pure plausibility gates: Y member-not-owner
    // and Z non-member leave X's bare owner-write
    // entries untouched; owner X's return replays;
    // a keyed entry is its owner's own and always
    // replays (demoted-owner rollback included); no
    // local copy proves nothing, bare stays owed.
    @Test
    fun bareOwnerWriteGate_plausibleOwnerOnly() {
        val g = group()
        assertFalse(
            GroupRepository.pendingOwnerWriteMayReplay(null, g, "y")
        )
        assertFalse(
            GroupRepository.pendingOwnerWriteMayReplay(null, g, "z")
        )
        assertTrue(
            GroupRepository.pendingOwnerWriteMayReplay(null, g, "x")
        )
        assertFalse(
            GroupRepository.pendingOwnerWriteMayReplay(null, null, "x")
        )
        assertTrue(
            GroupRepository.pendingOwnerWriteMayReplay("y", g, "y")
        )
    }

    // F2) Mirror gate: non-member Y/Z must not run
    // and clear X's bare mirror; a member replays
    // (single-account upgraded install included);
    // keyed entries are their owner's own.
    @Test
    fun bareMirrorGate_memberOnly() {
        val g = group()
        assertFalse(
            GroupRepository.pendingMirrorMayReplay(null, g, "z")
        )
        assertTrue(
            GroupRepository.pendingMirrorMayReplay(null, g, "y")
        )
        assertTrue(
            GroupRepository.pendingMirrorMayReplay(null, g, "x")
        )
        assertFalse(
            GroupRepository.pendingMirrorMayReplay(null, null, "x")
        )
        assertTrue(
            GroupRepository.pendingMirrorMayReplay("z", g, "z")
        )
    }

    private fun seedPending(entries: Map<String, Set<String>>) {
        GroupRepository.upsertGroupLocally(context, group())
        GroupRepository.restoreGroupStoreSnapshot(
            context,
            GroupRepository.snapshotGroupStore(context) + entries
        )
    }

    // F2) Wake gate: X's bare rename/target/period/
    // owner entries do not wake Y (member-not-owner)
    // or Z, and wake owner X on return; a keyed
    // entry wakes only its owner.
    @Test
    fun bareOwnerWriteWake_ownerOnly() {
        seedPending(
            mapOf(
                "pending_rename_sync_ids" to setOf("grp_r29b"),
                "pending_weekly_target_sync_ids" to setOf("grp_r29b"),
                "pending_target_period_sync_ids" to setOf("grp_r29b"),
                "pending_owner_sync_ids" to setOf("grp_r29b")
            )
        )
        assertFalse(GroupRepository.hasPendingGroupOps(context, "y"))
        assertFalse(GroupRepository.hasPendingGroupOps(context, "z"))
        assertTrue(GroupRepository.hasPendingGroupOps(context, "x"))

        GroupRepository.resetForTest(context)
        seedPending(
            mapOf(
                "pending_rename_sync_ids" to setOf("grp_r29b|y")
            )
        )
        assertTrue(GroupRepository.hasPendingGroupOps(context, "y"))
        assertFalse(GroupRepository.hasPendingGroupOps(context, "x"))
    }

    // F2) Wake gate, mirror twin: the bare mirror
    // wakes a member, never a non-member.
    @Test
    fun bareMirrorWake_memberOnly() {
        seedPending(
            mapOf(
                "pending_mirror_sync_ids" to setOf("grp_r29b")
            )
        )
        assertFalse(GroupRepository.hasPendingGroupOps(context, "z"))
        assertTrue(GroupRepository.hasPendingGroupOps(context, "y"))
        assertTrue(GroupRepository.hasPendingGroupOps(context, "x"))
    }

    // F3) The count itself stays deliberately
    // unfenced: a made tap lands signed-out with
    // its persistent dirty flag (only the VM status
    // / session effects are fenced).
    @Test
    fun adjustCount_stillLandsSignedOut() = runBlocking {
        GroupRepository.upsertGroupLocally(context, group())
        val result = GroupRepository.adjustMainGroupCount(
            context = context,
            userId = "x",
            displayName = "x",
            groupId = "grp_r29b",
            delta = 5L,
            todayDateKey = todayKey,
            pushToCloud = false
        )
        assertTrue(result.isSuccess)
        assertEquals(
            105L,
            GroupRepository.getGroupById(context, "grp_r29b")
                ?.members?.first { it.userId == "x" }
                ?.lifetimeTotalCount
        )
        assertTrue(
            "grp_r29b" in
                GroupRepository.getDirtyGroupSyncIds(context, "x")
        )
    }

    // F3) Strict fence truth table behind the VM
    // post-await check: only the same signed-in
    // account passes; switched and signed-out fail.
    @Test
    fun actorFence_strict() {
        assertTrue(GroupRepository.actorFenceAllows("x", "x"))
        assertFalse(GroupRepository.actorFenceAllows("y", "x"))
        assertFalse(GroupRepository.actorFenceAllows(null, "x"))
        assertFalse(GroupRepository.actorFenceAllows("x", ""))
    }

    // F3) Signed-out session: neither adjust entry
    // posts a status into it.
    @Test
    fun adjustStatus_notPostedSignedOut() {
        GroupRepository.upsertGroupLocally(context, group())
        val now = System.currentTimeMillis()
        val vm = MainViewModel(
            repository = DuroodRepository(
                localDb = db,
                firestore = FirebaseFirestore.getInstance(),
                auth = FirebaseAuth.getInstance(),
                appContext = context
            ),
            currentUserId = "x",
            fallbackDisplayName = "x",
            accountCreatedAtMillis = now - 86_400_000L,
            appContext = context
        )
        val store = androidx.lifecycle.ViewModelStore()
        store.put("r29b_vm", vm)
        try {
            vm.clearStatusMessage()
            ShadowLooper.idleMainLooper()
            vm.onAdjustMainGroupCount("grp_r29b", 5L)
            vm.onIncrementCustomZikrGroup("grp_r29b", 5L)
            ShadowLooper.idleMainLooper()
            Thread.sleep(200L)
            ShadowLooper.idleMainLooper()
            assertEquals(null, vm.uiState.value.statusMessage)
        } finally {
            store.clear()
        }
    }
}
