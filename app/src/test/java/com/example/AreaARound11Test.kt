package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.DuroodRepository
import com.example.data.local.AppDatabase
import com.example.data.local.CustomCounterEntity
import com.example.data.local.UserProfileEntity
import com.example.floating.FloatingCounterManager
import com.example.groups.GroupItem
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.notifications.ReminderScheduler
import com.example.sync.SyncWorker
import com.example.ui.BackupTransferState
import com.example.ui.MainViewModel
import com.example.ui.auth.setSignOutInFlightForTest
import com.example.ui.isAuthSessionChange
import com.example.ui.mainViewModelSessionKey
import com.example.widget.WidgetAndFloatingBridge
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLooper

// Round 11 Area A regression tests (written, not run here).
@RunWith(RobolectricTestRunner::class)
class AreaARound11Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        if (FirebaseApp.getApps(context).isEmpty()) {
            FirebaseApp.initializeApp(context)
        }
        // Round-4 triage C: offline Firestore fails fast
        // instead of landing a sync status up to 15s later
        // (see ExampleRobolectricTest setUp).
        runCatching { FirebaseFirestore.getInstance().disableNetwork() }
        FirebaseAuth.getInstance().signOut()
        setSignOutInFlightForTest(false)
        WidgetAndFloatingBridge.resetForTest(context)
        FloatingCounterManager.resetForTest(context)
        GroupRepository.resetForTest(context)
        runBlocking { ReminderScheduler.resetForTest(context) }
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        setSignOutInFlightForTest(false)
        WidgetAndFloatingBridge.resetForTest(context)
        FloatingCounterManager.resetForTest(context)
        GroupRepository.resetForTest(context)
        db.close()
    }

    private fun repo() = DuroodRepository(
        localDb = db,
        firestore = FirebaseFirestore.getInstance(),
        auth = FirebaseAuth.getInstance(),
        appContext = context
    )

    private fun seedProfile(userId: String) = runBlocking {
        db.userProfileDao().upsertProfile(
            UserProfileEntity(
                userId = userId, displayName = "Amina",
                setupCompleted = true,
                startedAtMillis = System.currentTimeMillis() - 86_400_000L,
                lastSyncedAtMillis = System.currentTimeMillis() - 60_000L
            )
        )
    }

    // P2-1: restored counter keeps its delta-preserving
    // baseline + recreated marker; sync total includes the
    // local unsynced delta AND the other device's delta.
    @Test
    fun restoredCounterBaselinePreservesUnsyncedTaps() = runBlocking {
        val userId = "r11a_restore_user"
        val now = System.currentTimeMillis()
        val exported = now - 86_400_000L
        seedProfile(userId)
        // Local: 100 counted, 80 synced -> 20 unsynced taps.
        db.customCounterDao().upsertCounter(
            CustomCounterEntity(
                id = "r11a_counter", userId = userId, name = "Zikr",
                targetCount = 1000L, currentCount = 100L,
                pendingSync = true, isDeleted = false,
                createdAtMillis = exported - 86_400_000L,
                updatedAtMillis = now - 1000L,
                lastSyncedCount = 80L
            )
        )
        val backup = """
            {"app":"1 Crore","version":2,"exportedAtMillis":$exported,
             "dailyCounts":[],
             "customCounters":[{"id":"r11a_counter","name":"Zikr",
               "targetCount":1000,"currentCount":90,
               "lastSyncedCount":90,
               "updatedAtMillis":${exported - 1000}}]}
        """.trimIndent()
        repo().restoreBackupJson(userId, backup).getOrThrow()
        val counter = db.customCounterDao().getCounter("r11a_counter")!!
        assertEquals(100L, counter.currentCount)
        assertEquals(
            "baseline preserved, not -1",
            80L, counter.lastSyncedCount
        )
        assertTrue(repo().isRecreatedCounter(userId, "r11a_counter"))
        // Other device pushed cloud 90 -> 110 (+20). Resolver
        // keeps local pending; push sends delta 20 -> 130.
        val resolved = DuroodRepository.resolveCustomCounterCount(
            local = counter, cloudCount = 110L,
            cloudUpdatedAtMillis = now
        )
        assertTrue(resolved.pendingSync)
        assertEquals(100L, resolved.count)
        assertEquals(80L, resolved.lastSyncedCount)
        assertEquals(130L, 110L + (resolved.count - resolved.lastSyncedCount))
        Unit
    }

    // P2-2: session key changes across sign-out/re-login and
    // account switch; first login is not a session change.
    @Test
    fun authSessionKeyAndChangeDetection() {
        assertNotEquals(
            mainViewModelSessionKey("user_a", 0),
            mainViewModelSessionKey("user_a", 1)
        )
        assertNotEquals(
            mainViewModelSessionKey("user_a", 1),
            mainViewModelSessionKey("user_b", 1)
        )
        assertFalse(isAuthSessionChange(null, "user_a"))
        assertFalse(isAuthSessionChange("user_a", "user_a"))
        assertTrue(isAuthSessionChange("user_a", null))
        assertTrue(isAuthSessionChange("user_a", "user_b"))
    }

    // P2-3: delete-confirm claim blocks export; a delete
    // dropped by sign-out clears the flag with a clear notice.
    @Test
    fun deleteConfirmWindowBlocksAndDroppedDeleteMessages() = runBlocking {
        val userId = "r11a_delete_user"
        seedProfile(userId)
        val vm = MainViewModel(
            repository = repo(), currentUserId = userId,
            fallbackDisplayName = "Amina",
            accountCreatedAtMillis = System.currentTimeMillis() - 86_400_000L,
            appContext = context
        )
        val store = androidx.lifecycle.ViewModelStore()
        store.put("r11a_vm", vm)
        // uiState is WhileSubscribed — bina collector ke
        // statusMessage kabhi emit nahi hota.
        // Round-4 triage C (flaky, passed rounds 2-3): record
        // every status emission. dropDelete sets the status
        // synchronously, but a late VM-init sync status could
        // overwrite it before the combine emitted, so polling
        // uiState.value never saw the delete message.
        val seenStatuses = java.util.Collections.synchronizedList(
            mutableListOf<String?>()
        )
        val uiCollector = launch(Dispatchers.Main) {
            vm.uiState.collect { seenStatuses.add(it.statusMessage) }
        }
        try {
            // Wait for VM init to settle (loading done + status
            // stable for ~1s) so no init writer can land after
            // the dropped delete and overwrite its message.
            val settleDeadline = System.currentTimeMillis() + 15_000L
            var lastStatus: String? = null
            var stableSince = System.currentTimeMillis()
            while (System.currentTimeMillis() < settleDeadline) {
                ShadowLooper.idleMainLooper()
                val state = vm.uiState.value
                if (state.isLoading || state.statusMessage != lastStatus) {
                    lastStatus = state.statusMessage
                    stableSince = System.currentTimeMillis()
                } else if (System.currentTimeMillis() - stableSince >= 1_000L) {
                    break
                }
                Thread.sleep(25L)
            }
            ShadowLooper.idleMainLooper()
            assertTrue(vm.backupTransferState.claimDeleteConfirm())
            assertFalse(
                "second confirm ignored",
                vm.backupTransferState.claimDeleteConfirm()
            )
            try {
                vm.exportBackupJson()
                fail("export must block in delete-confirm window")
            } catch (_: IllegalStateException) {
                // expected
            }
            setSignOutInFlightForTest(true)
            vm.deleteAccount { }
            assertFalse(vm.backupTransferState.deleteConfirmInFlight.value)
            // Round 25 Area A F2: dropped-delete message is
            // status-only now (dual notice+status showed it
            // twice). uiState combine is async — poll it.
            // Triage C: poll for THIS message — an init
            // status landing first raced the old
            // non-null poll.
            val deadline = System.currentTimeMillis() + 5_000L
            while (seenStatuses.none {
                    it?.contains("did not start") == true
                } && System.currentTimeMillis() < deadline
            ) {
                ShadowLooper.idleMainLooper()
                Thread.sleep(25L)
            }
            val droppedMessage = seenStatuses.lastOrNull {
                it?.contains("did not start") == true
            }
            assertTrue(droppedMessage != null)
            assertTrue(droppedMessage!!.contains("Nothing was deleted"))
            assertNull(vm.backupTransferState.notice.value)
            assertFalse(
                WidgetAndFloatingBridge.isDeletionInProgress(context, userId)
            )
        } finally {
            uiCollector.cancel()
            setSignOutInFlightForTest(false)
            store.clear()
            ShadowLooper.idleMainLooper()
        }
        Unit
    }

    // P2-4: pill (main + group + pending arm) refuses during
    // sign-out and under the signed-out marker.
    @Test
    fun floatingEnableGatedOnSignedInAndNotSigningOut() {
        val userId = "r11a_pill_user"
        WidgetAndFloatingBridge.setActiveUserId(context, userId)
        FloatingCounterManager.setOverlayPermissionOverrideForTest(true)
        val group = GroupItem(
            id = "r11a_group", name = "Circle", inviteCode = "ABC123",
            type = GroupType.MAIN_DUROOD, creatorUserId = userId,
            members = emptyList()
        )
        setSignOutInFlightForTest(true)
        try {
            assertFalse(FloatingCounterManager.canEnableFloatingButton(context))
            assertFalse(FloatingCounterManager.requestEnableFloatingButton(context))
            assertFalse(FloatingCounterManager.toggleFloatingButton(context))
            assertFalse(
                FloatingCounterManager.toggleGroupFloatingButton(context, group)
            )
            assertFalse(FloatingCounterManager.startFloatingButton(context))
            assertFalse(
                FloatingCounterManager.startGroupFloatingButton(context, group)
            )
            FloatingCounterManager.setPendingStartAfterPermission(context, true)
            assertFalse(
                FloatingCounterManager.isPendingStartAfterPermission(context)
            )
            assertFalse(FloatingCounterManager.isRunning(context))
        } finally {
            setSignOutInFlightForTest(false)
        }
        // Signed-out marker alone also blocks.
        WidgetAndFloatingBridge.setActiveUserId(context, null)
        assertFalse(FloatingCounterManager.canEnableFloatingButton(context))
        assertFalse(FloatingCounterManager.requestEnableFloatingButton(context))
    }

    // P3-1: VM-held notice survives (state holder) and the
    // export claim is double-tap / stale-clear safe.
    @Test
    fun noticeHeldAndExportClaimSafe() {
        val transfer = BackupTransferState()
        transfer.setNotice("Backup saved successfully.")
        assertEquals("Backup saved successfully.", transfer.notice.value)
        transfer.clearNoticeIfCurrent("some older notice")
        assertEquals("Backup saved successfully.", transfer.notice.value)
        transfer.clearNoticeIfCurrent("Backup saved successfully.")
        assertNull(transfer.notice.value)

        val first = transfer.claimExport()
        assertTrue(first != null)
        assertNull("double-tap gets no claim", transfer.claimExport())
        assertTrue(transfer.stashExportBytes(byteArrayOf(1, 2), first))
        assertFalse(
            "stale claim cannot clear the live export",
            transfer.clearExport(claim = first!! + 99L)
        )
        assertEquals(2, transfer.pendingExportBytes!!.size)
        assertTrue(transfer.exportInFlight.value)
        assertTrue(transfer.clearExport(first))
        assertFalse(transfer.exportInFlight.value)
        assertNull(transfer.pendingExportBytes)
    }

    // P3-2: restore caps at 1,000 active with a clear count;
    // cloud-pull allowance never goes negative.
    @Test
    fun restoreCapsCountersWithClearMessage() = runBlocking {
        val userId = "r11a_cap_user"
        val now = System.currentTimeMillis()
        seedProfile(userId)
        for (i in 0 until DuroodRepository.MAX_CUSTOM_COUNTERS - 1) {
            db.customCounterDao().upsertCounter(
                CustomCounterEntity(
                    id = "r11a_cap_$i", userId = userId, name = "C$i",
                    targetCount = 10L, currentCount = 0L,
                    pendingSync = false,
                    createdAtMillis = now, updatedAtMillis = now,
                    lastSyncedCount = 0L
                )
            )
        }
        val backup = """
            {"app":"1 Crore","version":2,"exportedAtMillis":$now,
             "dailyCounts":[],
             "customCounters":[
               {"id":"r11a_new_1","name":"N1","targetCount":10,
                "currentCount":1,"lastSyncedCount":1},
               {"id":"r11a_new_2","name":"N2","targetCount":10,
                "currentCount":2,"lastSyncedCount":2},
               {"id":"r11a_new_3","name":"N3","targetCount":10,
                "currentCount":3,"lastSyncedCount":3}]}
        """.trimIndent()
        val outcome = repo().restoreBackupJson(userId, backup).getOrThrow()
        assertEquals(
            DuroodRepository.MAX_CUSTOM_COUNTERS,
            db.customCounterDao().getActiveCounters(userId).size
        )
        assertTrue(outcome.skippedEntries >= 2)
        assertTrue(outcome.warnings.joinToString(" ").contains("2 counter(s) were not restored"))
        assertTrue(
            outcome.warnings.joinToString(" ").contains(
                DuroodRepository.MAX_CUSTOM_COUNTERS.toString()
            )
        )
        assertEquals(0, DuroodRepository.cloudCounterInsertAllowance(1000))
        assertEquals(0, DuroodRepository.cloudCounterInsertAllowance(1200))
        assertEquals(400, DuroodRepository.cloudCounterInsertAllowance(600))
        Unit
    }

    // P3-3: malformed docs salvage only exact counts.
    @Test
    fun malformedCloudDocSalvageExactCountsOnly() {
        val day = DuroodRepository.salvageCloudDay(
            "2026-12-01",
            mapOf(
                "count" to "5000",
                "dailyTarget" to "2600",
                "clientUpdatedAt" to 123L
            )
        )
        assertEquals(5000L, day!!.count)
        assertEquals(2600, day.dailyTarget)
        assertNull(
            DuroodRepository.salvageCloudDay(
                "2026-12-01", mapOf("count" to 10.5)
            )
        )
        assertNull(
            DuroodRepository.salvageCloudDay(
                "2026-12-01", mapOf("count" to "many")
            )
        )
        assertNull(DuroodRepository.salvageCloudDay("2026-12-01", null))
        val counter = DuroodRepository.salvageCloudCounter(
            "c1",
            mapOf(
                "currentCount" to 42L,
                "name" to 12345,
                "targetCount" to "1000"
            )
        )
        assertEquals(42L, counter!!.currentCount)
        assertEquals(1000L, counter.targetCount)
        assertNull(
            DuroodRepository.salvageCloudCounter(
                "c1", mapOf("name" to "Zikr")
            )
        )
        assertNull(repo().peekSyncWarning("r11a_no_warning_user"))
    }

    // P3-4: mixed non-retryable + transient retries; purely
    // non-retryable / already-in-progress does not.
    @Test
    fun syncWorkerMixedFailuresRetry() {
        val nonRetryable = IllegalStateException("permission")
        val transient = IllegalStateException("unavailable")
        val already = IllegalStateException("Sync already in progress")
        val isNonRetryable: (Throwable) -> Boolean = { it === nonRetryable }
        val isAlready: (Throwable) -> Boolean = { it === already }
        fun retry(sync: Throwable?, group: Throwable?) =
            SyncWorker.shouldRetrySyncWork(sync, group, isNonRetryable, isAlready)
        assertTrue(retry(nonRetryable, transient))
        assertTrue(retry(transient, nonRetryable))
        assertTrue(retry(already, transient))
        assertTrue(retry(transient, null))
        assertFalse(retry(nonRetryable, null))
        assertFalse(retry(nonRetryable, nonRetryable))
        assertFalse(retry(already, null))
        assertFalse(retry(already, nonRetryable))
        assertFalse(retry(null, null))
    }
}
