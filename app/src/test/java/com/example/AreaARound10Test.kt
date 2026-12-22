package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.BackupCodec
import com.example.data.DuroodRepository
import com.example.data.GlobalCounterStats
import com.example.data.GlobalStatsCache
import com.example.data.local.AppDatabase
import com.example.data.local.CustomCounterEntity
import com.example.data.local.UserProfileEntity
import com.example.groups.GroupRepository
import com.example.notifications.ReminderScheduler
import com.example.sync.NetworkMonitor
import com.example.sync.SyncWorker
import com.example.ui.BackupTransferState
import com.example.ui.MainViewModel
import com.example.ui.auth.setSignOutInFlightForTest
import com.example.widget.WidgetAndFloatingBridge
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLooper
import java.time.LocalDate

// Round 10 Area A regression tests.
@RunWith(RobolectricTestRunner::class)
class AreaARound10Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        if (FirebaseApp.getApps(context).isEmpty()) {
            FirebaseApp.initializeApp(context)
        }
        FirebaseAuth.getInstance().signOut()
        setSignOutInFlightForTest(false)
        WidgetAndFloatingBridge.resetForTest(context)
        GroupRepository.resetForTest(context)
        runBlocking { ReminderScheduler.resetForTest(context) }
        GlobalStatsCache.clearCache(context)
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        setSignOutInFlightForTest(false)
        WidgetAndFloatingBridge.resetForTest(context)
        GroupRepository.resetForTest(context)
        GlobalStatsCache.clearCache(context)
        db.close()
    }

    private fun repo() = DuroodRepository(
        localDb = db,
        firestore = FirebaseFirestore.getInstance(),
        auth = FirebaseAuth.getInstance(),
        appContext = context
    )

    private fun viewModel(userId: String): MainViewModel {
        val now = System.currentTimeMillis()
        return MainViewModel(
            repository = repo(),
            currentUserId = userId,
            fallbackDisplayName = "Amina",
            accountCreatedAtMillis = now - 86_400_000L,
            appContext = context
        )
    }

    // P2-1: while sign-out is in flight, mutable VM operations
    // (counter tap, export, restore, delete) all refuse.
    @Test
    fun signOutInFlightBlocksMutableOperations() = runBlocking {
        val userId = "r10a_signout_user"
        db.userProfileDao().upsertProfile(
            UserProfileEntity(
                userId = userId, displayName = "Amina",
                setupCompleted = true,
                startedAtMillis = System.currentTimeMillis() - 86_400_000L
            )
        )
        val vm = viewModel(userId)
        val store = androidx.lifecycle.ViewModelStore()
        store.put("r10a_vm", vm)
        try {
            ShadowLooper.idleMainLooper()
            setSignOutInFlightForTest(true)

            vm.onTapPlusOne()
            ShadowLooper.idleMainLooper()
            assertNull(
                "counter tap must not write during sign-out",
                db.dailyCountDao().getDay(userId, LocalDate.now().toString())
            )

            var exportRefused = false
            try {
                vm.exportBackupJson()
            } catch (_: IllegalStateException) {
                exportRefused = true
            }
            assertTrue("export must refuse during sign-out", exportRefused)

            vm.restoreBackupJson("""{"app":"1 Crore","dailyCounts":[]}""")
            vm.deleteAccount { }
            ShadowLooper.idleMainLooper()
            assertFalse(
                "delete must not start during sign-out",
                WidgetAndFloatingBridge.isDeletionInProgress(context, userId)
            )
        } finally {
            setSignOutInFlightForTest(false)
            store.clear()
            ShadowLooper.idleMainLooper()
        }
        Unit
    }

    // P2-2 + Round 11 P2-1: an explicitly restored counter is
    // a re-creation — fresh createdAt plus the recreated
    // marker block the deleted-elsewhere purge, while the
    // baseline is restoreBaseline (delta-preserving), not -1.
    @Test
    fun restoredCounterSurvivesDeletedElsewherePurge() = runBlocking {
        val userId = "r10a_restore_user"
        val now = System.currentTimeMillis()
        val exported = now - 7L * 86_400_000L
        db.userProfileDao().upsertProfile(
            UserProfileEntity(
                userId = userId, displayName = "Amina",
                setupCompleted = true,
                startedAtMillis = exported - 86_400_000L,
                lastSyncedAtMillis = now - 60_000L
            )
        )
        // Local row from before the counter was deleted elsewhere.
        db.customCounterDao().upsertCounter(
            CustomCounterEntity(
                id = "r10a_counter", userId = userId, name = "Zikr",
                targetCount = 1000L, currentCount = 80L,
                pendingSync = false, isDeleted = false,
                createdAtMillis = exported - 86_400_000L,
                updatedAtMillis = exported - 1000L,
                lastSyncedCount = 80L
            )
        )
        val backup = """
            {"app":"1 Crore","version":2,"exportedAtMillis":$exported,
             "dailyCounts":[],
             "customCounters":[{"id":"r10a_counter","name":"Zikr",
               "targetCount":1000,"currentCount":90,
               "lastSyncedCount":90,
               "updatedAtMillis":${exported - 1000}}]}
        """.trimIndent()
        val restoreStartedAt = System.currentTimeMillis()
        repo().restoreBackupJson(userId, backup).getOrThrow()
        val counter = db.customCounterDao().getCounter("r10a_counter")!!
        assertEquals(90L, counter.currentCount)
        assertTrue(counter.pendingSync)
        assertEquals(
            "baseline = restoreBaseline (backup 90/90 over local 80/80)",
            90L, counter.lastSyncedCount
        )
        assertTrue(
            "recreated marker blocks the purge",
            repo().isRecreatedCounter(userId, "r10a_counter")
        )
        assertTrue(
            "createdAt must be fresh, not the backup's old stamp",
            counter.createdAtMillis >= restoreStartedAt
        )
        Unit
    }

    // P3-1: permission/auth/deleted failures are non-retryable
    // (worker ends the run as success; periodic series survives),
    // everything else still retries.
    @Test
    fun syncWorkerNonRetryableClassification() {
        assertTrue(
            SyncWorker.isNonRetryableSyncFailure(
                FirebaseFirestoreException.Code.PERMISSION_DENIED,
                isAuthException = false, message = null
            )
        )
        assertTrue(
            SyncWorker.isNonRetryableSyncFailure(
                FirebaseFirestoreException.Code.UNAUTHENTICATED,
                isAuthException = false, message = null
            )
        )
        assertTrue(
            SyncWorker.isNonRetryableSyncFailure(
                null, isAuthException = true, message = null
            )
        )
        assertTrue(
            SyncWorker.isNonRetryableSyncFailure(
                null, isAuthException = false,
                message = DuroodRepository
                    .ACCOUNT_DELETED_ON_ANOTHER_DEVICE_MESSAGE
            )
        )
        assertFalse(
            SyncWorker.isNonRetryableSyncFailure(
                FirebaseFirestoreException.Code.UNAVAILABLE,
                isAuthException = false, message = "unavailable"
            )
        )
        assertFalse(
            SyncWorker.isNonRetryableSyncFailure(
                null, isAuthException = false, message = "timed out"
            )
        )
    }

    // P3-2: transfer state holds bytes/flags until taken/cleared.
    @Test
    fun backupTransferStateSurvivesUntilTaken() {
        val transfer = BackupTransferState()
        transfer.exportInFlight.value = true
        transfer.stashExportBytes(byteArrayOf(1, 2, 3))
        assertTrue(transfer.exportPickerPending.value)
        assertEquals(3, transfer.pendingExportBytes!!.size)
        val taken = transfer.takeExportBytes()
        assertEquals(3, taken!!.size)
        assertNull(transfer.pendingExportBytes)
        assertFalse(transfer.exportPickerPending.value)
        // Missing bytes are detectable (Settings reports them).
        assertNull(transfer.takeExportBytes())
        transfer.stashExportBytes(byteArrayOf(9))
        transfer.clearExport()
        assertNull(transfer.pendingExportBytes)
        assertFalse(transfer.exportInFlight.value)
        transfer.pendingRestoreJson.value = "{}"
        assertEquals("{}", transfer.pendingRestoreJson.value)
    }

    // P3-4: only the active/default network drives online state.
    @Test
    fun networkCallbackOnlyActiveDrivesState() {
        // Non-active network lost while active is online: online.
        assertTrue(
            NetworkMonitor.resolveCallbackOnline(
                eventIsActiveOrNoActive = false,
                eventOnline = false,
                activeOnline = true
            )
        )
        // Non-active network available while active is offline.
        assertFalse(
            NetworkMonitor.resolveCallbackOnline(
                eventIsActiveOrNoActive = false,
                eventOnline = true,
                activeOnline = false
            )
        )
        // Active network lost: offline.
        assertFalse(
            NetworkMonitor.resolveCallbackOnline(
                eventIsActiveOrNoActive = true,
                eventOnline = false,
                activeOnline = true
            )
        )
        // Active network available: online.
        assertTrue(
            NetworkMonitor.resolveCallbackOnline(
                eventIsActiveOrNoActive = true,
                eventOnline = true,
                activeOnline = false
            )
        )
        // Capabilities unreadable: fall back to active state.
        assertTrue(
            NetworkMonitor.resolveCallbackOnline(
                eventIsActiveOrNoActive = true,
                eventOnline = null,
                activeOnline = true
            )
        )
    }

    // P3-5: creation caps at the backup limit with a clear message.
    @Test
    fun customCounterCreationCappedAtBackupLimit() = runBlocking {
        val userId = "r10a_cap_user"
        val now = System.currentTimeMillis()
        for (i in 0 until DuroodRepository.MAX_CUSTOM_COUNTERS - 1) {
            db.customCounterDao().upsertCounter(
                CustomCounterEntity(
                    id = "r10a_cap_$i", userId = userId, name = "C$i",
                    targetCount = 10L, currentCount = 0L,
                    pendingSync = false,
                    createdAtMillis = now, updatedAtMillis = now
                )
            )
        }
        // The 1,000th still creates.
        repo().createCustomCounter(userId, "Last", 10L)
        assertEquals(
            DuroodRepository.MAX_CUSTOM_COUNTERS,
            db.customCounterDao().getActiveCounters(userId).size
        )
        // The 1,001st refuses with the limit in the message, so
        // backup export can never hard-fail on counter count.
        try {
            repo().createCustomCounter(userId, "OneTooMany", 10L)
            fail("creation past the cap must refuse")
        } catch (e: IllegalStateException) {
            assertTrue(
                e.message!!.contains(
                    DuroodRepository.MAX_CUSTOM_COUNTERS.toString()
                )
            )
        }
        assertEquals(
            BackupCodec.MAX_BACKUP_COUNTERS,
            DuroodRepository.MAX_CUSTOM_COUNTERS
        )
        Unit
    }

    // P3-6: fetchedAt=1 never parses/saves as a fetch time, and a
    // cache-source listener snapshot does not detach the listener
    // or stop recovery — only the server snapshot does.
    @Test
    fun globalStatsCacheSnapshotDoesNotPoisonOrStopRecovery() {
        val serverUpdated = System.currentTimeMillis() - 60_000L
        val parsed = GlobalStatsCache.parseGlobalStatsDocument(
            true,
            mapOf(
                "totalCount" to 123_456L,
                "userCount" to 42L,
                "updatedAtMillis" to serverUpdated
            ),
            fetchedAtMillis = 1L
        )
        assertNotNull(parsed)
        assertEquals("poison fetchedAt becomes unknown", 0L, parsed!!.fetchedAtMillis)
        assertEquals(serverUpdated, parsed.serverUpdatedAtMillis)

        GlobalStatsCache.saveCached(context, parsed)
        assertNull(
            "implausible fetch time must not persist",
            GlobalStatsCache.getCached(context)
        )
        val sane = parsed.copy(
            fetchedAtMillis = System.currentTimeMillis()
        )
        GlobalStatsCache.saveCached(context, sane)
        assertEquals(sane.totalCount, GlobalStatsCache.getCached(context)!!.totalCount)

        val userId = "r10a_global_user"
        runBlocking {
            db.userProfileDao().upsertProfile(
                UserProfileEntity(
                    userId = userId, displayName = "Amina",
                    setupCompleted = true
                )
            )
        }
        val vm = viewModel(userId)
        val store = androidx.lifecycle.ViewModelStore()
        store.put("r10a_global_vm", vm)
        try {
            ShadowLooper.idleMainLooper()
            var removed = 0
            var captured: ((GlobalCounterStats, Boolean) -> Unit)? = null
            assertTrue(
                vm.attachGlobalStatsListenerIfNeeded { onLoaded, _, _ ->
                    captured = onLoaded
                    ({ removed++ })
                }
            )
            // Cache-source snapshot first: listener stays attached.
            captured!!.invoke(sane, false)
            ShadowLooper.idleMainLooper()
            assertEquals(
                "cache snapshot must not detach the listener",
                0, removed
            )
            // Server snapshot: recovery stops, listener removed.
            captured!!.invoke(sane, true)
            ShadowLooper.idleMainLooper()
            assertEquals(1, removed)
        } finally {
            store.clear()
            ShadowLooper.idleMainLooper()
        }
    }

    // P3-7: a malformed cloud doc parses to null, never throws.
    @Test
    fun malformedCloudDocGuardedPerDocument() {
        assertNull(
            DuroodRepository.parseCloudDocOrNull<String>("bad-doc") {
                throw RuntimeException("type mismatch")
            }
        )
        assertEquals(
            "ok",
            DuroodRepository.parseCloudDocOrNull("good-doc") { "ok" }
        )
        assertNull(
            DuroodRepository.parseCloudDocOrNull<String>("missing") { null }
        )
    }

    // P3-8: fractional longs are dropped and counted, never
    // truncated into restored values.
    @Test
    fun backupCodecRejectsFractionalLongs() {
        val today = LocalDate.now().toString()
        val json = """
            {
              "app": "1 Crore",
              "exportedAtMillis": 1700000000000.5,
              "profile": {"displayName": "Amina", "dailyTarget": 2600,
                          "startedAtMillis": 1700000000000.5},
              "dailyCounts": [
                {"dateKey": "$today", "count": 100.9},
                {"dateKey": "2026-12-01", "count": 50,
                 "lastSyncedCount": 49.5},
                {"dateKey": "2026-12-02", "count": 70,
                 "lastSyncedCount": 70}
              ],
              "customCounters": [
                {"id": "frac1", "name": "Frac", "targetCount": 1000,
                 "currentCount": 10.5},
                {"id": "frac2", "name": "Frac2", "targetCount": 1000.5,
                 "currentCount": 10},
                {"id": "ok1", "name": "Ok", "targetCount": 1000,
                 "currentCount": 10, "lastSyncedCount": 10}
              ],
              "groupDailyLedger": {
                "group1": {"2026-12-01": 12.5, "2026-12-02": 12}
              }
            }
        """.trimIndent()
        val payload = BackupCodec.decode(json)
        assertEquals(0L, payload.exportedAtMillis)
        assertNull(payload.startedAtMillis)
        assertEquals(
            "only the exact-integral day survives",
            listOf("2026-12-02" to 70L), payload.days
        )
        assertEquals(2, payload.droppedDays)
        assertEquals(1, payload.customCounters.size)
        assertEquals("ok1", payload.customCounters[0].id)
        assertEquals(2, payload.droppedCounters)
        assertEquals(
            mapOf("2026-12-02" to 12L),
            payload.groupDailyLedger["group1"]
        )
        assertEquals(1, payload.droppedLedgerDays)
        // Exact values still decode whole.
        val valid = BackupCodec.decode(
            """
            {"app":"1 Crore","dailyCounts":[
              {"dateKey":"$today","count":100,"lastSyncedCount":100}],
             "customCounters":[
              {"id":"ok1","name":"Ok","targetCount":1000,
               "currentCount":10}]}
            """.trimIndent()
        )
        assertEquals(listOf(today to 100L), valid.days)
        assertEquals(0, valid.droppedDays)
        assertEquals(0, valid.droppedCounters)
    }
}
