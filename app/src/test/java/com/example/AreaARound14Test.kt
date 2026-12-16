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
import com.example.data.local.DailyCountEntity
import com.example.data.local.UserProfileEntity
import com.example.floating.FloatingCounterManager
import com.example.notifications.ReminderScheduler
import com.example.notifications.SavedReminderSchedule
import com.example.sync.SyncWorker
import com.example.ui.MainViewModel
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

// Round 14 Area A regression tests (written, not run here).
@RunWith(RobolectricTestRunner::class)
class AreaARound14Test {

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
        GlobalStatsCache.clearCache(context)
        db.close()
    }

    private fun repository(): DuroodRepository = DuroodRepository(
        localDb = db,
        firestore = FirebaseFirestore.getInstance(),
        auth = FirebaseAuth.getInstance()
    )

    private fun viewModel(uid: String): MainViewModel = MainViewModel(
        repository = repository(),
        currentUserId = uid,
        fallbackDisplayName = "Tester",
        accountCreatedAtMillis = 1_700_000_000_000L,
        appContext = context
    )

    private fun awaitReminderConfig(
        r1Hour: Int,
        r2Hour: Int
    ): SavedReminderSchedule? {
        val deadline = System.currentTimeMillis() + 5_000L
        var cfg = ReminderScheduler.getSavedScheduleConfig(context)
        while ((cfg?.r1Hour != r1Hour || cfg.r2Hour != r2Hour) &&
            System.currentTimeMillis() < deadline
        ) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(20L)
            cfg = ReminderScheduler.getSavedScheduleConfig(context)
        }
        return cfg
    }

    // P2-1: malformed cloud profile heals per-field by
    // stamp — salvageable newer cloud fields survive,
    // unreadable/unstamped fields heal from local, and
    // target/reminders are coerced on both sides.
    @Test
    fun malformedProfileHealMergesPerFieldByStamp() {
        val localStamp = 1_700_000_000_000L
        val cloudStamp = localStamp + 10_000L
        val local = UserProfileEntity(
            userId = "u",
            displayName = "Local Name",
            dailyTarget = 0,
            setupCompleted = true,
            reminder1Hour = 18,
            reminder1Minute = 0,
            reminder2Hour = 21,
            reminder2Minute = 30,
            remindersEnabled = true,
            startedAtMillis = localStamp,
            pendingSync = false,
            updatedAtMillis = localStamp,
            displayNameUpdatedAtMillis = localStamp,
            dailyTargetUpdatedAtMillis = localStamp,
            remindersUpdatedAtMillis = localStamp,
            themeUpdatedAtMillis = localStamp
        )
        val cloud = DuroodRepository.salvageCloudProfile(
            mapOf(
                // The malformed field that broke parsing.
                "setupCompleted" to "true",
                "displayName" to "Cloud Name",
                "displayNameUpdatedAtMillis" to cloudStamp,
                // Numeric string salvages exactly.
                "dailyTarget" to "5000",
                "dailyTargetUpdatedAtMillis" to cloudStamp,
                // Out-of-range hour coerces; fractional
                // minute is unreadable and heals from local.
                "reminder1Hour" to 99L,
                "reminder1Minute" to 15L,
                "reminder2Hour" to 7L,
                "reminder2Minute" to 1.5,
                "remindersEnabled" to "false",
                "remindersUpdatedAtMillis" to cloudStamp,
                // Wrong-typed theme never salvages.
                "themeMode" to 42L,
                "themeUpdatedAtMillis" to cloudStamp,
                "startedAtMillis" to (localStamp - 5_000L)
            )
        )
        assertEquals("Cloud Name", cloud.displayName)
        assertEquals(5000, cloud.dailyTarget)
        assertEquals(23, cloud.reminder1Hour)
        assertNull(cloud.reminder2Minute)
        assertEquals(false, cloud.remindersEnabled)
        assertNull(cloud.themeMode)

        val merged = DuroodRepository.mergeMalformedProfileHeal(
            local, cloud
        )
        assertEquals("Cloud Name", merged.displayName)
        assertEquals(5000, merged.dailyTarget)
        assertEquals(23, merged.reminder1Hour)
        assertEquals(15, merged.reminder1Minute)
        assertEquals(7, merged.reminder2Hour)
        // Unreadable cloud field healed from local.
        assertEquals(30, merged.reminder2Minute)
        assertEquals(false, merged.remindersEnabled)
        assertEquals("bw", merged.themeMode)
        assertEquals(localStamp - 5_000L, merged.startedAtMillis)
        assertEquals(cloudStamp, merged.displayNameUpdatedAtMillis)
        assertEquals(cloudStamp, merged.remindersUpdatedAtMillis)

        // An unstamped cloud stub (defaults) must never
        // revert the setup-complete local row, and the
        // local target/reminders coerce into range.
        val stub = DuroodRepository.salvageCloudProfile(
            mapOf(
                "displayName" to "Friend",
                "dailyTarget" to 2600L,
                "reminder1Hour" to 18L,
                "remindersEnabled" to true
            )
        )
        val healedFromLocal =
            DuroodRepository.mergeMalformedProfileHeal(
                local.copy(
                    dailyTarget = 99_000_000,
                    reminder1Hour = 99,
                    reminder1Minute = 99
                ),
                stub
            )
        assertEquals("Local Name", healedFromLocal.displayName)
        assertEquals(
            DuroodRepository.ONE_CRORE.toInt(),
            healedFromLocal.dailyTarget
        )
        assertEquals(23, healedFromLocal.reminder1Hour)
        assertEquals(59, healedFromLocal.reminder1Minute)
        assertEquals(true, healedFromLocal.remindersEnabled)
    }

    // P2-2: setup arms the LATEST profile's reminders via
    // the generation-guarded path, not a snapshot/defaults.
    @Test
    fun setupArmsLatestProfileReminders() = runBlocking {
        val uid = "setup_user"
        db.userProfileDao().upsertProfile(
            UserProfileEntity(
                userId = uid,
                displayName = "Tester",
                setupCompleted = false,
                reminder1Hour = 6,
                reminder1Minute = 15,
                reminder2Hour = 7,
                reminder2Minute = 45
            )
        )
        WidgetAndFloatingBridge.setActiveUserId(context, uid)
        ReminderScheduler.resetForTest(context)
        val vm = viewModel(uid)
        val store = androidx.lifecycle.ViewModelStore()
        store.put("main", vm)
        try {
            vm.onCompleteSetup("Tester", 2600)
            val cfg = awaitReminderConfig(6, 7)
            assertNotNull(cfg)
            assertEquals(6, cfg!!.r1Hour)
            assertEquals(15, cfg.r1Minute)
            assertEquals(7, cfg.r2Hour)
            assertEquals(45, cfg.r2Minute)
        } finally {
            store.clear()
        }
        Unit
    }

    // P2-2: restore arms the restored (latest) profile.
    @Test
    fun restoreArmsLatestProfileReminders() = runBlocking {
        val uid = "restore_user"
        val oldStamp = 1_700_000_000_000L
        db.userProfileDao().upsertProfile(
            UserProfileEntity(
                userId = uid,
                displayName = "Tester",
                setupCompleted = true,
                reminder1Hour = 18,
                reminder2Hour = 21,
                updatedAtMillis = oldStamp,
                remindersUpdatedAtMillis = oldStamp
            )
        )
        WidgetAndFloatingBridge.setActiveUserId(context, uid)
        ReminderScheduler.resetForTest(context)
        val vm = viewModel(uid)
        val store = androidx.lifecycle.ViewModelStore()
        store.put("main", vm)
        try {
            val now = System.currentTimeMillis()
            vm.restoreBackupJson(
                """
                {
                  "app": "1 Crore",
                  "exportedAtMillis": $now,
                  "profile": {
                    "displayName": "Tester",
                    "dailyTarget": 2600,
                    "reminder1Hour": 5,
                    "reminder1Minute": 30,
                    "reminder2Hour": 6,
                    "reminder2Minute": 45,
                    "remindersEnabled": true,
                    "startedAtMillis": $oldStamp,
                    "themeMode": "bw",
                    "remindersUpdatedAtMillis": $now
                  },
                  "dailyCounts": [
                    {"dateKey": "2026-12-01", "count": 100}
                  ],
                  "customCounters": []
                }
                """.trimIndent()
            )
            val cfg = awaitReminderConfig(5, 6)
            assertNotNull(cfg)
            assertEquals(5, cfg!!.r1Hour)
            assertEquals(30, cfg.r1Minute)
            assertEquals(6, cfg.r2Hour)
            assertEquals(45, cfg.r2Minute)
        } finally {
            store.clear()
        }
        Unit
    }

    // P3-1: threshold reset during a sync + the sync's
    // snapshot subtract must not double-clear the new
    // epoch's taps; a negative stored count coerces.
    @Test
    fun unsyncedTapEpochPreventsDoubleClear() {
        WidgetAndFloatingBridge.resetUnsyncedTapCount(context)
        repeat(90) { WidgetAndFloatingBridge.recordUnsyncedTap(context) }
        val snapshot =
            WidgetAndFloatingBridge.unsyncedTapSnapshot(context)
        assertEquals(90L, snapshot.count)
        // 10 taps during the sync hit the threshold (reset,
        // new epoch), then 10 more land in the new epoch.
        repeat(20) { WidgetAndFloatingBridge.recordUnsyncedTap(context) }
        assertEquals(
            10L, WidgetAndFloatingBridge.getUnsyncedTapCount(context)
        )
        // The sync succeeds and subtracts its snapshot —
        // the new epoch's 10 taps survive.
        WidgetAndFloatingBridge.subtractUnsyncedTaps(context, snapshot)
        assertEquals(
            10L, WidgetAndFloatingBridge.getUnsyncedTapCount(context)
        )
        // Same-epoch subtract still clears only the snapshot.
        val snapshot2 =
            WidgetAndFloatingBridge.unsyncedTapSnapshot(context)
        repeat(5) { WidgetAndFloatingBridge.recordUnsyncedTap(context) }
        WidgetAndFloatingBridge.subtractUnsyncedTaps(context, snapshot2)
        assertEquals(
            5L, WidgetAndFloatingBridge.getUnsyncedTapCount(context)
        )
        // Negative / over-threshold stored values.
        assertEquals(
            1L to false,
            WidgetAndFloatingBridge.nextUnsyncedTapState(-50L)
        )
        assertEquals(
            0L to true,
            WidgetAndFloatingBridge.nextUnsyncedTapState(99L)
        )
        assertEquals(
            0L to true,
            WidgetAndFloatingBridge.nextUnsyncedTapState(250L)
        )
    }

    // P3-2: database-flow retry backoff doubles, capped.
    @Test
    fun databaseRetryBackoffCapped() {
        assertEquals(1_000L, MainViewModel.databaseRetryDelayMillis(0L))
        assertEquals(2_000L, MainViewModel.databaseRetryDelayMillis(1L))
        assertEquals(4_000L, MainViewModel.databaseRetryDelayMillis(2L))
        assertEquals(16_000L, MainViewModel.databaseRetryDelayMillis(4L))
        assertEquals(30_000L, MainViewModel.databaseRetryDelayMillis(5L))
        assertEquals(30_000L, MainViewModel.databaseRetryDelayMillis(99L))
        assertEquals(1_000L, MainViewModel.databaseRetryDelayMillis(-1L))
    }

    // P3-3: strict-typed profile fields, every invalid
    // one counted; valid legacy shapes uncounted.
    @Test
    fun backupProfileInvalidFieldsCountedStrict() {
        val payload = BackupCodec.decode(
            """
            {
              "profile": {
                "displayName": 123,
                "dailyTarget": "500",
                "reminder1Hour": "6",
                "reminder1Minute": 60,
                "reminder2Hour": 24,
                "reminder2Minute": 1.5,
                "remindersEnabled": "yes",
                "startedAtMillis": "1700000000000",
                "themeMode": 42,
                "displayNameUpdatedAtMillis": "1700000000000"
              },
              "dailyCounts": [],
              "customCounters": []
            }
            """.trimIndent()
        )
        assertNull(payload.displayName)
        assertNull(payload.dailyTarget)
        assertNull(payload.reminder1Hour)
        assertNull(payload.reminder1Minute)
        assertNull(payload.reminder2Hour)
        assertNull(payload.reminder2Minute)
        assertNull(payload.remindersEnabled)
        assertNull(payload.startedAtMillis)
        assertNull(payload.themeMode)
        assertEquals(0L, payload.displayNameUpdatedAtMillis)
        assertEquals(10, payload.droppedProfileFields)

        // Valid types (started 0 = unknown, legacy theme
        // string) drop nothing.
        val valid = BackupCodec.decode(
            """
            {
              "profile": {
                "displayName": "Tester",
                "dailyTarget": 500,
                "reminder1Hour": 6,
                "reminder1Minute": 15,
                "reminder2Hour": 7,
                "reminder2Minute": 45,
                "remindersEnabled": false,
                "startedAtMillis": 0,
                "themeMode": "red"
              },
              "dailyCounts": [],
              "customCounters": []
            }
            """.trimIndent()
        )
        assertEquals(0, valid.droppedProfileFields)
        assertEquals(500, valid.dailyTarget)
        assertEquals(false, valid.remindersEnabled)
        assertNull(valid.startedAtMillis)
        assertEquals("bw", valid.themeMode)
    }

    // P3-3: ledger excess/invalid groups count their DAYS.
    @Test
    fun backupLedgerExcessCountsPerDay() {
        val json = StringBuilder()
        json.append("{\"groupDailyLedger\": {")
        for (i in 0..BackupCodec.MAX_BACKUP_LEDGER_GROUPS) {
            if (i > 0) json.append(",")
            json.append(
                "\"g$i\": {\"2026-12-01\": 1, \"2026-12-02\": 2, " +
                    "\"2026-12-03\": 3}"
            )
        }
        json.append("}}")
        val payload = BackupCodec.decode(json.toString())
        // One group past the cap, carrying 3 days.
        assertEquals(3, payload.droppedLedgerDays)
        assertEquals(
            BackupCodec.MAX_BACKUP_LEDGER_GROUPS,
            payload.groupDailyLedger.size
        )

        val invalid = BackupCodec.decode(
            """
            {"groupDailyLedger": {
              "bad id!": {"2026-12-01": 1, "2026-12-02": 2,
                          "2026-12-03": 3, "2026-12-04": 4}
            }}
            """.trimIndent()
        )
        assertEquals(4, invalid.droppedLedgerDays)
        assertTrue(invalid.groupDailyLedger.isEmpty())
    }

    // P3-4: stale global-stats copies never regress the
    // accepted copy or the cache.
    @Test
    fun globalStatsMonotonicGuard() {
        val now = System.currentTimeMillis()
        val newer = GlobalCounterStats(
            totalCount = 200L, userCount = 20L,
            fetchedAtMillis = now, serverUpdatedAtMillis = now
        )
        val stale = GlobalCounterStats(
            totalCount = 100L, userCount = 10L,
            fetchedAtMillis = now - 60_000L,
            serverUpdatedAtMillis = now - 60_000L
        )
        assertTrue(GlobalStatsCache.shouldAcceptStats(null, stale))
        assertFalse(GlobalStatsCache.shouldAcceptStats(newer, stale))
        assertTrue(GlobalStatsCache.shouldAcceptStats(stale, newer))
        // Equal fetchedAt, older server version: reject.
        assertFalse(
            GlobalStatsCache.shouldAcceptStats(
                newer,
                newer.copy(
                    totalCount = 150L,
                    serverUpdatedAtMillis = now - 1_000L
                )
            )
        )
        // Unknown fetchedAt never replaces a known one.
        assertFalse(
            GlobalStatsCache.shouldAcceptStats(
                newer, stale.copy(fetchedAtMillis = 0L)
            )
        )

        GlobalStatsCache.clearCache(context)
        GlobalStatsCache.saveCached(context, newer)
        GlobalStatsCache.saveCached(context, stale)
        assertEquals(200L, GlobalStatsCache.getCached(context)?.totalCount)
    }

    // P3-5: a pending-check DB failure classifies as
    // retry (transient), never masked by sibling success.
    @Test
    fun syncWorkerPendingErrorClassified() {
        val transient = IllegalStateException("database locked")
        val nonRetryable = IllegalStateException("permission")
        fun retry(
            sync: Throwable?,
            group: Throwable?,
            pending: Throwable?
        ): Boolean = SyncWorker.shouldRetrySyncWork(
            syncError = sync,
            groupError = group,
            isNonRetryable = { it === nonRetryable },
            isAlreadyInProgress = { false },
            pendingError = pending
        )
        assertTrue(retry(null, null, transient))
        assertFalse(retry(null, null, nonRetryable))
        assertFalse(retry(null, null, null))
        assertTrue(retry(nonRetryable, null, transient))
    }

    // P3-6: cancelAll clears the saved schedule; evaluate
    // with no signed-in user returns false, never throws.
    @Test
    fun reminderCancelClearsAndEvaluateGuardsAuth() = runBlocking {
        val uid = "reminder_user"
        WidgetAndFloatingBridge.setActiveUserId(context, uid)
        ReminderScheduler.resetForTest(context)
        ReminderScheduler.scheduleReminders(
            context = context,
            enabled = true,
            r1Hour = 6, r1Minute = 15,
            r2Hour = 7, r2Minute = 45,
            userId = uid
        )
        assertNotNull(ReminderScheduler.getSavedScheduleConfig(context))
        ReminderScheduler.cancelAll(context)
        assertNull(ReminderScheduler.getSavedScheduleConfig(context))
        // Signed out (setUp): guarded auth read, no throw.
        assertFalse(
            ReminderScheduler.evaluateAndSendReminder(
                context = context,
                slotOverride = 1,
                dbOverride = db
            )
        )
        Unit
    }

    // P3-7: overlay recheck only for its own generation.
    @Test
    fun floatingRecheckGenerationGuard() {
        assertTrue(
            FloatingCounterManager.overlayRecheckStillCurrent(
                capturedGeneration = 5L,
                currentGeneration = 5L,
                persistedRunning = true
            )
        )
        // Stop+restart bumped the generation: the old
        // recheck must not stop the new pill.
        assertFalse(
            FloatingCounterManager.overlayRecheckStillCurrent(
                capturedGeneration = 5L,
                currentGeneration = 7L,
                persistedRunning = true
            )
        )
        assertFalse(
            FloatingCounterManager.overlayRecheckStillCurrent(
                capturedGeneration = 5L,
                currentGeneration = 5L,
                persistedRunning = false
            )
        )
    }

    // P3-8: name truncation never splits a surrogate pair.
    @Test
    fun nameTruncationSurrogateSafe() = runBlocking {
        val emoji = "\uD83D\uDE00"
        val boundary = "a".repeat(79) + emoji + "tail"
        val cleaned = DuroodRepository.cleanProfileName(boundary)
        assertEquals(79, cleaned.length)
        assertFalse(cleaned.last().isHighSurrogate())
        assertEquals(
            79,
            DuroodRepository.sanitizeCloudName(boundary, "Friend")
                .length
        )
        // A pair fully inside the cap survives whole.
        val inside = "a".repeat(78) + emoji
        assertEquals(80, DuroodRepository.cleanProfileName(inside).length)

        // DAO counter rename at the boundary.
        val dao = db.customCounterDao()
        dao.upsertCounter(
            CustomCounterEntity(
                id = "c1", userId = "u", name = "Old",
                targetCount = 100L, currentCount = 0L
            )
        )
        dao.updateCounterMeta(
            userId = "u", counterId = "c1",
            name = boundary, targetCount = 100L,
            nowMillis = 1_700_000_000_000L
        )
        assertEquals(79, dao.getCounter("c1")?.name?.length)

        // Repository display-name update at the boundary.
        db.userProfileDao().upsertProfile(
            UserProfileEntity(
                userId = "u", displayName = "Old",
                setupCompleted = true
            )
        )
        repository().updateDisplayName("u", boundary)
        assertEquals(
            79, db.userProfileDao().getProfile("u")?.displayName?.length
        )
        Unit
    }

    // P3-9: existence/count via COUNT/EXISTS queries.
    @Test
    fun existenceAndCountQueries() = runBlocking {
        val uid = "exists_user"
        assertFalse(db.dailyCountDao().hasAnyDay(uid))
        assertFalse(db.customCounterDao().hasAnyActiveCounter(uid))
        assertNull(db.dailyCountDao().getEarliestDateKey(uid, "2026-12-31"))
        assertFalse(repository().hasLocalExistingData(uid))

        db.dailyCountDao().upsertDay(
            DailyCountEntity(
                userId = uid, dateKey = "2026-12-02", count = 5L
            )
        )
        db.dailyCountDao().upsertDay(
            DailyCountEntity(
                userId = uid, dateKey = "2026-12-01", count = 7L
            )
        )
        assertTrue(db.dailyCountDao().hasAnyDay(uid))
        assertEquals(
            "2026-12-01", db.dailyCountDao().getEarliestDateKey(uid, "2026-12-31")
        )
        assertTrue(repository().hasLocalExistingData(uid))

        db.customCounterDao().upsertCounter(
            CustomCounterEntity(
                id = "cx", userId = uid, name = "X",
                targetCount = 100L, currentCount = 0L
            )
        )
        assertTrue(db.customCounterDao().hasAnyActiveCounter(uid))
        assertEquals(1, db.customCounterDao().countActiveCounters(uid))
        db.customCounterDao().markCounterDeleted(
            uid, "cx", nowMillis = 1_700_000_000_000L
        )
        assertFalse(db.customCounterDao().hasAnyActiveCounter(uid))
        assertEquals(0, db.customCounterDao().countActiveCounters(uid))
        Unit
    }
}
