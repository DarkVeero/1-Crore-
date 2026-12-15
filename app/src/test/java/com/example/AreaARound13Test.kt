package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.BackupCodec
import com.example.data.DuroodRepository
import com.example.data.local.AppDatabase
import com.example.data.local.CustomCounterEntity
import com.example.data.local.UserProfileEntity
import com.example.data.remote.FirestoreCustomCounter
import com.example.data.remote.FirestoreDailyCount
import com.example.notifications.ReminderScheduler
import com.example.sync.NetworkMonitor
import com.example.sync.SyncWorker
import com.example.ui.BackupTransferState
import com.example.ui.MainViewModel
import com.example.ui.screens.HOME_CUSTOM_COUNTER_PREVIEW_LIMIT
import com.example.ui.screens.homeCustomCounterPreview
import com.example.widget.OneCroreWidgetProvider
import com.example.widget.WidgetAndFloatingBridge
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLooper

// Round 13 Area A regression tests (written, not run here).
@RunWith(RobolectricTestRunner::class)
class AreaARound13Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        if (FirebaseApp.getApps(context).isEmpty()) {
            FirebaseApp.initializeApp(context)
        }
        FirebaseAuth.getInstance().signOut()
        WidgetAndFloatingBridge.resetForTest(context)
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        WidgetAndFloatingBridge.resetForTest(context)
        db.close()
    }

    private fun viewModel(uid: String): MainViewModel {
        val repo = DuroodRepository(
            localDb = db,
            firestore = FirebaseFirestore.getInstance(),
            auth = FirebaseAuth.getInstance()
        )
        return MainViewModel(
            repository = repo,
            currentUserId = uid,
            fallbackDisplayName = "Tester",
            accountCreatedAtMillis = 1_700_000_000_000L,
            appContext = context
        )
    }

    // P2-1: malformed cloud profile with no setup-complete
    // local row to heal from is reported, not plain success.
    @Test
    fun malformedCloudProfileWarningMatrix() {
        assertNotNull(
            DuroodRepository.malformedCloudProfileWarning(
                cloudDocExists = true,
                cloudProfileParsed = false,
                localSetupCompleted = false
            )
        )
        // Healable from local: no warning (the push heals it).
        assertNull(
            DuroodRepository.malformedCloudProfileWarning(
                cloudDocExists = true,
                cloudProfileParsed = false,
                localSetupCompleted = true
            )
        )
        // Parsed profile / missing doc: nothing damaged.
        assertNull(
            DuroodRepository.malformedCloudProfileWarning(
                cloudDocExists = true,
                cloudProfileParsed = true,
                localSetupCompleted = false
            )
        )
        assertNull(
            DuroodRepository.malformedCloudProfileWarning(
                cloudDocExists = false,
                cloudProfileParsed = false,
                localSetupCompleted = false
            )
        )
    }

    // P2-2: two rapid reminder edits — the armed schedule is
    // the LATEST edit, never the superseded snapshot.
    @Test
    fun reminderLatestEditWins() = runBlocking {
        val uid = "reminder_user"
        db.userProfileDao().upsertProfile(
            UserProfileEntity(
                userId = uid,
                displayName = "Tester",
                setupCompleted = true,
                reminder1Hour = 18,
                reminder2Hour = 21
            )
        )
        WidgetAndFloatingBridge.setActiveUserId(context, uid)
        ReminderScheduler.resetForTest(context)
        val vm = viewModel(uid)
        val store = androidx.lifecycle.ViewModelStore()
        store.put("main", vm)
        try {
            vm.onUpdateReminders(true, 6, 15, 7, 45)
            vm.onUpdateReminders(true, 9, 5, 10, 55)
            val deadline = System.currentTimeMillis() + 5_000L
            var cfg = ReminderScheduler.getSavedScheduleConfig(context)
            while ((cfg?.r1Hour != 9 || cfg.r2Hour != 10) &&
                System.currentTimeMillis() < deadline
            ) {
                ShadowLooper.idleMainLooper()
                Thread.sleep(20L)
                cfg = ReminderScheduler.getSavedScheduleConfig(context)
            }
            assertNotNull(cfg)
            assertEquals(9, cfg!!.r1Hour)
            assertEquals(5, cfg.r1Minute)
            assertEquals(10, cfg.r2Hour)
            assertEquals(55, cfg.r2Minute)
        } finally {
            store.clear()
        }
        Unit
    }

    // P3-1: healed models carry the FRESH salvage, bounded.
    @Test
    fun healedModelsUseFreshSalvageBounded() {
        val now = 1_700_000_000_000L
        val day = DuroodRepository.healedDayModel(
            uid = "u",
            fresh = FirestoreDailyCount(
                id = "2026-12-15", userId = "stale",
                dateKey = "2026-12-15",
                count = DuroodRepository.MAX_COUNT + 5L,
                clientUpdatedAt = now + 365L * 86_400_000L,
                manualEditAtMillis = now - 1000L,
                dailyTarget = 99_000_000
            ),
            nowMillis = now
        )
        assertEquals("u", day.userId)
        assertEquals(DuroodRepository.MAX_COUNT, day.count)
        assertEquals(now + 7L * 86_400_000L, day.clientUpdatedAt)
        assertEquals(now - 1000L, day.manualEditAtMillis)
        assertEquals(0, day.dailyTarget)

        val counter = DuroodRepository.healedCounterModel(
            uid = "u",
            fresh = FirestoreCustomCounter(
                id = "c1", userId = "stale", name = "Fresh Name",
                targetCount = 500L,
                currentCount = DuroodRepository.MAX_COUNT + 1L,
                clientUpdatedAt = now, manualEditAtMillis = 0L
            ),
            localName = "Local Name",
            localTargetCount = 100L,
            nowMillis = now
        )
        assertEquals("Fresh Name", counter.name)
        assertEquals(500L, counter.targetCount)
        assertEquals(DuroodRepository.MAX_COUNT, counter.currentCount)
    }

    // P3-2: sync success subtracts only its snapshot taps;
    // taps landing during the sync survive.
    @Test
    fun unsyncedTapSubtractKeepsNewerTaps() {
        WidgetAndFloatingBridge.resetUnsyncedTapCount(context)
        repeat(5) { WidgetAndFloatingBridge.recordUnsyncedTap(context) }
        assertEquals(
            5L, WidgetAndFloatingBridge.getUnsyncedTapCount(context)
        )
        // Snapshot was 3; 2 taps landed during the sync.
        WidgetAndFloatingBridge.subtractUnsyncedTaps(context, 3L)
        assertEquals(
            2L, WidgetAndFloatingBridge.getUnsyncedTapCount(context)
        )
        // Over-subtract floors at 0, never negative.
        WidgetAndFloatingBridge.subtractUnsyncedTaps(context, 99L)
        assertEquals(
            0L, WidgetAndFloatingBridge.getUnsyncedTapCount(context)
        )
    }

    // P3-3: other-account counter skips warn with a count.
    @Test
    fun otherAccountCounterWarningCounted() {
        assertNull(DuroodRepository.otherAccountCounterWarning(0))
        val warning = DuroodRepository.otherAccountCounterWarning(2)
        assertNotNull(warning)
        assertTrue(warning!!.contains("2 counter(s)"))
        assertTrue(warning.contains("another account"))
    }

    // P3-4: delete-confirm blocks while export / restore-read
    // runs (and vice versa), like logout.
    @Test
    fun deleteBlockedDuringExportAndRestoreRead() {
        val transfer = BackupTransferState()
        val exportClaim = transfer.claimExport()
        assertNotNull(exportClaim)
        assertNull(
            "delete blocked during export picker/write",
            transfer.claimDeleteConfirmToken()
        )
        transfer.finishExport()
        val deleteToken = transfer.claimDeleteConfirmToken()
        assertNotNull(deleteToken)
        assertNull(
            "export blocked during delete-confirm",
            transfer.claimExport()
        )
        assertEquals(
            "restore-read blocked during delete-confirm",
            -1L, transfer.claimRestoreRead()
        )
        assertTrue(transfer.clearDeleteConfirm(deleteToken))

        val restoreClaim = transfer.claimRestoreRead()
        assertTrue(restoreClaim > 0L)
        assertNull(
            "delete blocked during restore read",
            transfer.claimDeleteConfirmToken()
        )
        assertTrue(transfer.finishRestoreRead(restoreClaim))
        assertNotNull(transfer.claimDeleteConfirmToken())
    }

    // P3-5: a stale listener's late error does not remove
    // the newer listener.
    @Test
    fun globalStatsStaleErrorKeepsNewerListener() {
        val vm = viewModel("stats_user")
        val store = androidx.lifecycle.ViewModelStore()
        store.put("main", vm)
        try {
            var removed1 = 0
            var error1: ((Exception) -> Unit)? = null
            assertTrue(
                vm.attachGlobalStatsListenerIfNeeded { _, _, onError ->
                    error1 = onError
                    { removed1++ }
                }
            )
            error1!!.invoke(IllegalStateException("first listener died"))
            ShadowLooper.idleMainLooper()
            assertEquals(1, removed1)

            var removed2 = 0
            var error2: ((Exception) -> Unit)? = null
            assertTrue(
                vm.attachGlobalStatsListenerIfNeeded { _, _, onError ->
                    error2 = onError
                    { removed2++ }
                }
            )
            // Stale error from listener 1 lands late.
            error1!!.invoke(IllegalStateException("stale error"))
            ShadowLooper.idleMainLooper()
            assertEquals(
                "newer listener survives stale error", 0, removed2
            )
            var duplicateCalled = false
            assertTrue(
                vm.attachGlobalStatsListenerIfNeeded { _, _, _ ->
                    duplicateCalled = true
                    null
                }
            )
            assertFalse(
                "listener 2 still attached", duplicateCalled
            )
            // Its own error still removes it.
            error2!!.invoke(IllegalStateException("second died"))
            ShadowLooper.idleMainLooper()
            assertEquals(1, removed2)
        } finally {
            store.clear()
        }
    }

    // P3-6: a hasPendingGroupOps throw is wrapped and
    // classified (transient retries, non-retryable ends).
    @Test
    fun pendingGroupOpsFailureClassified() = runBlocking {
        val failed = SyncWorker.runCatchingCancellable<Boolean> {
            throw IllegalStateException("corrupt pending ops")
        }
        assertTrue(failed.isFailure)
        assertTrue(
            SyncWorker.shouldRetrySyncWork(
                syncError = failed.exceptionOrNull(),
                groupError = null,
                isNonRetryable = { false },
                isAlreadyInProgress = { false }
            )
        )
        assertFalse(
            SyncWorker.shouldRetrySyncWork(
                syncError = failed.exceptionOrNull(),
                groupError = null,
                isNonRetryable = { true },
                isAlreadyInProgress = { false }
            )
        )
        Unit
    }

    // P3-7: callback registration failure is caught for the
    // last-known fallback instead of crashing the collector.
    @Test
    fun networkCallbackRegistrationFailureCaught() {
        assertFalse(
            NetworkMonitor.tryRegisterNetworkCallback {
                throw SecurityException("callback limit")
            }
        )
        var registered = false
        assertTrue(
            NetworkMonitor.tryRegisterNetworkCallback {
                registered = true
            }
        )
        assertTrue(registered)
    }

    // P3-8: token commit retries; only a persisted token is
    // embedded.
    @Test
    fun widgetTokenCommitRetriesAndEmbedGate() {
        var attempts = 0
        assertTrue(
            OneCroreWidgetProvider.persistWidgetToken(attempts = 3) {
                attempts++
                attempts >= 3
            }
        )
        assertEquals(3, attempts)
        assertFalse(
            OneCroreWidgetProvider.persistWidgetToken(attempts = 3) {
                false
            }
        )
        assertFalse(OneCroreWidgetProvider.shouldEmbedWidgetToken(""))
        // Round 39 Area A F2 supersedes: only a
        // canonical UUID token may embed.
        assertFalse(
            OneCroreWidgetProvider.shouldEmbedWidgetToken("token")
        )
        assertTrue(
            OneCroreWidgetProvider.shouldEmbedWidgetToken(
                java.util.UUID.randomUUID().toString()
            )
        )
        assertTrue(
            OneCroreWidgetProvider.widgetActionToken(context)
                .isNotBlank()
        )
    }

    // P3-9: over-long backup names are invalid + counted,
    // never silently truncated.
    @Test
    fun backupLongNamesCountedInvalid() {
        val longName = "x".repeat(81)
        val okName = "y".repeat(80)
        val payload = BackupCodec.decode(
            """
            {
              "profile": {"displayName": "$longName"},
              "dailyCounts": [],
              "customCounters": [
                {"id": "c1", "name": "$longName",
                 "targetCount": 100, "currentCount": 5},
                {"id": "c2", "name": "$okName",
                 "targetCount": 100, "currentCount": 7}
              ]
            }
            """.trimIndent()
        )
        assertNull(payload.displayName)
        assertEquals(1, payload.droppedProfileFields)
        assertEquals(1, payload.droppedCounters)
        assertEquals(1, payload.customCounters.size)
        assertEquals(okName, payload.customCounters[0].name)
    }

    // P3-10: Home preview is bounded at the cap.
    @Test
    fun homeCustomCounterPreviewBounded() {
        val counters = (1..1000).toList()
        assertEquals(
            HOME_CUSTOM_COUNTER_PREVIEW_LIMIT,
            homeCustomCounterPreview(counters).size
        )
        assertEquals(
            (1..HOME_CUSTOM_COUNTER_PREVIEW_LIMIT).toList(),
            homeCustomCounterPreview(counters)
        )
        assertEquals(3, homeCustomCounterPreview(listOf(1, 2, 3)).size)
        assertTrue(homeCustomCounterPreview(counters, limit = 0).isEmpty())
    }

    // P3-11: cap insert counts active rows in SQL; deleted
    // rows do not consume the cap.
    @Test
    fun insertCounterCapUsesActiveCount() = runBlocking {
        val dao = db.customCounterDao()
        fun counter(id: String) = CustomCounterEntity(
            id = id, userId = "cap_user", name = id,
            targetCount = 100L, currentCount = 0L,
            pendingSync = false, isDeleted = false,
            createdAtMillis = 1L, updatedAtMillis = 1L
        )
        assertEquals(1, dao.insertCounterIfUnderCap(counter("a"), cap = 2))
        assertEquals(1, dao.insertCounterIfUnderCap(counter("b"), cap = 2))
        assertEquals(2, dao.countActiveCounters("cap_user"))
        assertEquals(0, dao.insertCounterIfUnderCap(counter("c"), cap = 2))
        dao.markCounterDeleted("cap_user", "a", nowMillis = 2L)
        assertEquals(1, dao.countActiveCounters("cap_user"))
        assertEquals(1, dao.insertCounterIfUnderCap(counter("c"), cap = 2))
        Unit
    }

    // P3-12: wipe paging stops when a page repeats (deletes
    // not landing) instead of looping forever.
    @Test
    fun wipePageProgressGuard() {
        assertTrue(
            DuroodRepository.wipePageMadeProgress(
                emptySet(), setOf("a", "b")
            )
        )
        assertTrue(
            DuroodRepository.wipePageMadeProgress(
                setOf("a", "b"), setOf("c", "d")
            )
        )
        assertFalse(
            DuroodRepository.wipePageMadeProgress(
                setOf("a", "b"), setOf("a", "b")
            )
        )
    }
}
