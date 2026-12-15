package com.example

import android.content.Context
import android.content.Intent
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.BackupCodec
import com.example.data.DuroodRepository
import com.example.data.local.AppDatabase
import com.example.data.local.CustomCounterEntity
import com.example.data.local.DailyCountEntity
import com.example.data.local.UserProfileEntity
import com.example.floating.FloatingCounterManager
import com.example.notifications.ReminderScheduler
import com.example.widget.OneCroreWidgetProvider
import com.example.widget.WidgetAndFloatingBridge
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.LocalDate

// Round 3 Area A (counter/history/settings) regression tests.
@RunWith(RobolectricTestRunner::class)
class AreaARound3Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        if (FirebaseApp.getApps(context).isEmpty()) {
            FirebaseApp.initializeApp(context)
        }
        WidgetAndFloatingBridge.resetForTest(context)
        FloatingCounterManager.resetForTest(context)
        context.getSharedPreferences("one_crore_manual_edit_conflicts", Context.MODE_PRIVATE)
            .edit().clear().commit()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        WidgetAndFloatingBridge.resetForTest(context)
        FloatingCounterManager.resetForTest(context)
        db.close()
    }

    private fun repo() = DuroodRepository(
        localDb = db,
        firestore = FirebaseFirestore.getInstance(),
        auth = FirebaseAuth.getInstance(),
        appContext = context
    )

    // P1-2: restore baseline never re-pushes an already-synced count.
    @Test
    fun restoreBaselineRules() {
        val exported = 1_796_000_000_000L
        // Backup wins, carries baseline 550 of 600: only 50 unsynced.
        assertEquals(
            550L,
            DuroodRepository.restoreBaseline(
                localCount = 500L, localBaseline = 500L, localIsManualEdit = false,
                backupCount = 600L, backupBaseline = 550L,
                backupUpdatedAtMillis = exported - 1_000L, exportedAtMillis = exported
            )
        )
        // Backup wins, old backup with export time: treated synced.
        assertEquals(
            600L,
            DuroodRepository.restoreBaseline(
                localCount = 500L, localBaseline = 450L, localIsManualEdit = false,
                backupCount = 600L, backupBaseline = -1L,
                backupUpdatedAtMillis = exported - 1_000L, exportedAtMillis = exported
            )
        )
        // No export evidence: preserve local baseline (Round 2).
        assertEquals(
            450L,
            DuroodRepository.restoreBaseline(
                localCount = 500L, localBaseline = 450L, localIsManualEdit = false,
                backupCount = 600L, backupBaseline = -1L,
                backupUpdatedAtMillis = 0L, exportedAtMillis = 0L
            )
        )
        // Local taps beyond backup: preserve local delta baseline.
        assertEquals(
            650L,
            DuroodRepository.restoreBaseline(
                localCount = 700L, localBaseline = 650L, localIsManualEdit = false,
                backupCount = 600L, backupBaseline = 600L,
                backupUpdatedAtMillis = exported - 1_000L, exportedAtMillis = exported
            )
        )
        // Manual edit pending: baseline untouched (absolute push).
        assertEquals(
            450L,
            DuroodRepository.restoreBaseline(
                localCount = 500L, localBaseline = 450L, localIsManualEdit = true,
                backupCount = 600L, backupBaseline = 600L,
                backupUpdatedAtMillis = exported - 1_000L, exportedAtMillis = exported
            )
        )
    }

    // P1-2 integration: exported backup restore sets baseline to the
    // merged count (day + counter), so the next sync sends delta 0.
    @Test
    fun restoreExportedBackupDoesNotDoubleDelta() = runBlocking {
        val userId = "r3a_restore_user"
        val today = LocalDate.now().toString()
        val exported = System.currentTimeMillis() - 60_000L
        db.userProfileDao().upsertProfile(
            UserProfileEntity(userId = userId, displayName = "A", setupCompleted = true)
        )
        db.dailyCountDao().upsertDay(
            DailyCountEntity(
                userId = userId, dateKey = today, count = 500L,
                pendingSync = false, lastSyncedCount = 500L
            )
        )
        db.customCounterDao().upsertCounter(
            CustomCounterEntity(
                id = "c1", userId = userId, name = "C", targetCount = 1000L,
                currentCount = 80L, pendingSync = false, lastSyncedCount = 80L
            )
        )
        val backup = """
            {"app":"1 Crore","version":2,"exportedAtMillis":$exported,
             "dailyCounts":[{"dateKey":"$today","count":600,
               "updatedAtMillis":${exported - 1000},"lastSyncedCount":580}],
             "customCounters":[{"id":"c1","name":"C","targetCount":1000,
               "currentCount":90,"lastSyncedCount":90,
               "updatedAtMillis":${exported - 1000}}]}
        """.trimIndent()
        repo().restoreBackupJson(userId, backup).getOrThrow()
        val day = db.dailyCountDao().getDay(userId, today)!!
        assertEquals(600L, day.count)
        assertEquals("only backup's unsynced 20 may push", 580L, day.lastSyncedCount)
        val counter = db.customCounterDao().getCounter("c1")!!
        assertEquals(90L, counter.currentCount)
        // Round 10 Area A P2-2: a restored counter is a
        // re-creation (baseline -1, fresh createdAt) so the
        // deleted-elsewhere purge can never hard-delete it;
        // delta still cannot double — the push falls back to
        // the cloud count as baseline.
        assertEquals(-1L, counter.lastSyncedCount)
    }

    // P2-5: cloud bounds.
    @Test
    fun cloudFieldBounds() {
        val today = LocalDate.of(2026, 12, 15)
        assertTrue(DuroodRepository.isValidCloudDateKey("2026-12-15", today))
        assertTrue(DuroodRepository.isValidCloudDateKey("2026-12-17", today))
        assertFalse(DuroodRepository.isValidCloudDateKey("2026-12-20", today))
        assertFalse(DuroodRepository.isValidCloudDateKey("1999-12-31", today))
        assertFalse(DuroodRepository.isValidCloudDateKey("../../etc", today))
        assertFalse(DuroodRepository.isValidCloudDateKey("2026-02-30", today))
        assertEquals(0L, DuroodRepository.boundedCloudMillis(1L))
        assertEquals(0L, DuroodRepository.boundedCloudMillis(-5L))
        val now = 1_796_000_000_000L
        assertEquals(
            now + 7L * 24 * 3600 * 1000,
            DuroodRepository.boundedCloudMillis(Long.MAX_VALUE, now)
        )
        assertEquals(80, DuroodRepository.sanitizeCloudName("x".repeat(500), "F").length)
        assertEquals("F", DuroodRepository.sanitizeCloudName("  ", "F"))
        assertEquals(100_000_000L, DuroodRepository.sanitizeCloudTarget(Long.MAX_VALUE))
        assertEquals(1L, DuroodRepository.sanitizeCloudTarget(0L))
        assertEquals(0, DuroodRepository.sanitizeCloudDailyTarget(999_999_999))
        assertEquals(2600, DuroodRepository.sanitizeCloudDailyTarget(2600))
        assertFalse(DuroodRepository.isValidCloudCounterId("a/b"))
        assertTrue(DuroodRepository.isValidCloudCounterId("abc-123_X"))
    }

    // P2-2/P2-4: compare-and-upsert + other-user steal guard.
    @Test
    fun mergeCompareUpsertGuards() = runBlocking {
        val userId = "r3a_merge_user"
        val today = LocalDate.now().toString()
        db.dailyCountDao().upsertDay(
            DailyCountEntity(userId = userId, dateKey = today, count = 100L, updatedAtMillis = 500L)
        )
        // Stale snapshot: must not land.
        assertFalse(
            db.dailyCountDao().upsertDayIfUnchanged(
                expected = DailyCountEntity(
                    userId = userId, dateKey = today, count = 99L, updatedAtMillis = 500L
                ),
                entity = DailyCountEntity(userId = userId, dateKey = today, count = 50L)
            )
        )
        assertEquals(100L, db.dailyCountDao().getDay(userId, today)!!.count)
        // Exact snapshot: lands.
        assertTrue(
            db.dailyCountDao().upsertDayIfUnchanged(
                expected = db.dailyCountDao().getDay(userId, today),
                entity = DailyCountEntity(userId = userId, dateKey = today, count = 150L)
            )
        )
        // Insert-if-absent refuses when a row appeared meanwhile.
        assertFalse(
            db.dailyCountDao().upsertDayIfUnchanged(
                expected = null,
                entity = DailyCountEntity(userId = userId, dateKey = today, count = 1L)
            )
        )

        db.customCounterDao().upsertCounter(
            CustomCounterEntity(
                id = "foreign", userId = "someone_else", name = "F",
                targetCount = 10L, currentCount = 9L
            )
        )
        assertFalse(
            db.customCounterDao().upsertCounterIfUnchanged(
                expected = null,
                entity = CustomCounterEntity(
                    id = "foreign", userId = userId, name = "Stolen",
                    targetCount = 10L, currentCount = 99L
                )
            )
        )
        val foreign = db.customCounterDao().getCounter("foreign")!!
        assertEquals("someone_else", foreign.userId)
        assertEquals(9L, foreign.currentCount)
    }

    // P2-1: repush markers reset baselines to -1, pending set.
    @Test
    fun failedDeleteRepushMarkers() = runBlocking {
        val userId = "r3a_delete_user"
        val today = LocalDate.now().toString()
        db.dailyCountDao().upsertDay(
            DailyCountEntity(
                userId = userId, dateKey = today, count = 500L,
                pendingSync = false, lastSyncedCount = 500L
            )
        )
        db.customCounterDao().upsertCounter(
            CustomCounterEntity(
                id = "c1", userId = userId, name = "C", targetCount = 100L,
                currentCount = 50L, pendingSync = false, lastSyncedCount = 50L,
                createdAtMillis = 1_000L
            )
        )
        db.dailyCountDao().markAllDaysForRepush(userId)
        db.customCounterDao().markAllCountersForRepush(userId)
        val day = db.dailyCountDao().getDay(userId, today)!!
        assertTrue(day.pendingSync)
        assertEquals(-1L, day.lastSyncedCount)
        val counter = db.customCounterDao().getCounter("c1")!!
        assertTrue(counter.pendingSync)
        assertEquals("baseline -1 blocks deleted-elsewhere purge", -1L, counter.lastSyncedCount)
    }

    // P3: log 0 creates no row; rebase cap.
    // Round 43 Area A F2 supersedes "adjust never
    // lowers over-cap": adjust heals to the clamped
    // base first, then applies the delta.
    @Test
    fun adjustCapLogZeroAndRebaseCap() = runBlocking {
        val userId = "r3a_adjust_user"
        val today = LocalDate.now().toString()
        db.dailyCountDao().upsertDay(
            DailyCountEntity(userId = userId, dateKey = today, count = 150_000_000L)
        )
        db.dailyCountDao().adjustDay(userId, today, 5L, 1_000L)
        assertEquals(100_000_000L, db.dailyCountDao().getDay(userId, today)!!.count)
        db.dailyCountDao().adjustDay(userId, today, -10L, 2_000L)
        assertEquals(99_999_990L, db.dailyCountDao().getDay(userId, today)!!.count)

        db.customCounterDao().upsertCounter(
            CustomCounterEntity(
                id = "big", userId = userId, name = "Big", targetCount = 10L,
                currentCount = 150_000_000L
            )
        )
        db.customCounterDao().adjustCounter(userId, "big", 5L, 1_000L)
        assertEquals(100_000_000L, db.customCounterDao().getCounter("big")!!.currentCount)

        // Absent date to 0 / below: no row.
        val past = LocalDate.now().minusDays(3).toString()
        db.dailyCountDao().setDayCount(userId, past, 0L, 1_000L)
        assertNull(db.dailyCountDao().getDay(userId, past))
        db.dailyCountDao().adjustDay(userId, past, -5L, 1_000L)
        assertNull(db.dailyCountDao().getDay(userId, past))

        // Rebase caps at 100M.
        db.dailyCountDao().upsertDay(
            DailyCountEntity(
                userId = userId, dateKey = past, count = 100_000_000L,
                pendingSync = true, lastSyncedCount = 90_000_000L
            )
        )
        db.dailyCountDao().rebaseDayAfterPush(userId, past, 90_000_000L, 99_999_999L)
        assertEquals(100_000_000L, db.dailyCountDao().getDay(userId, past)!!.count)
    }

    // P3: codec encode validation + entry caps + baseline round-trip.
    @Test
    fun codecEncodeValidateCapsAndBaselineRoundTrip() {
        val today = LocalDate.now().toString()
        // Long counter name fails loudly at encode.
        try {
            BackupCodec.encode(
                null, emptyList(),
                listOf(
                    CustomCounterEntity(
                        id = "c1", userId = "u", name = "x".repeat(100),
                        targetCount = 10L, currentCount = 1L
                    )
                )
            )
            fail("encode of long counter name should throw")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("counter name"))
        }
        // Duplicate days fail loudly.
        try {
            BackupCodec.encode(
                null,
                listOf(
                    DailyCountEntity(userId = "u", dateKey = today, count = 1L),
                    DailyCountEntity(userId = "u", dateKey = today, count = 2L)
                )
            )
            fail("encode of duplicate days should throw")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("duplicate"))
        }
        // Entry cap: excess counters dropped + counted.
        val many = buildString {
            append("{\"app\":\"1 Crore\",\"customCounters\":[")
            for (i in 0..BackupCodec.MAX_BACKUP_COUNTERS) {
                if (i > 0) append(",")
                append("{\"id\":\"c$i\",\"name\":\"C\",\"targetCount\":10,\"currentCount\":1}")
            }
            append("]}")
        }
        val payload = BackupCodec.decode(many)
        assertEquals(BackupCodec.MAX_BACKUP_COUNTERS, payload.customCounters.size)
        assertEquals(1, payload.droppedCounters)

        // Baseline survives encode -> decode.
        val encoded = BackupCodec.encode(
            UserProfileEntity(userId = "u", displayName = "A", setupCompleted = true),
            listOf(
                DailyCountEntity(
                    userId = "u", dateKey = today, count = 600L,
                    lastSyncedCount = 580L, updatedAtMillis = 1_700_000_000_000L
                )
            ),
            listOf(
                CustomCounterEntity(
                    id = "c1", userId = "u", name = "C", targetCount = 100L,
                    currentCount = 90L, lastSyncedCount = 85L,
                    updatedAtMillis = 1_700_000_000_000L
                )
            )
        )
        val decoded = BackupCodec.decode(encoded)
        assertEquals(580L, decoded.dayLastSyncedCounts[today])
        assertEquals(85L, decoded.customCounters[0].lastSyncedCount)
        assertTrue(decoded.exportedAtMillis > 0L)
        assertTrue(BackupCodec.verifyBackupRoundTrip(encoded).isSuccess)
    }

    // P2-7: widget identity must match Firebase uid.
    @Test
    fun widgetIdentityVerification() {
        val signedIn = WidgetAndFloatingBridge.FirebaseIdentity(true, "uid_a")
        val signedOutAuth = WidgetAndFloatingBridge.FirebaseIdentity(true, null)
        val noAuth = WidgetAndFloatingBridge.FirebaseIdentity(false, null)
        // Stale stored id replaced by signed-in uid.
        assertEquals(
            "uid_a",
            WidgetAndFloatingBridge.verifiedUserId(null, "uid_old", signedIn, false)
        )
        // Override mismatch refuses.
        assertEquals(
            WidgetAndFloatingBridge.FALLBACK_USER_ID,
            WidgetAndFloatingBridge.verifiedUserId("uid_b", "uid_a", signedIn, false)
        )
        // Signed out refuses even with stored id.
        assertEquals(
            WidgetAndFloatingBridge.FALLBACK_USER_ID,
            WidgetAndFloatingBridge.verifiedUserId(null, "uid_a", signedOutAuth, false)
        )
        // Auth unavailable: stored fallback, unless signed out.
        assertEquals(
            "uid_a",
            WidgetAndFloatingBridge.verifiedUserId(null, "uid_a", noAuth, false)
        )
        assertEquals(
            WidgetAndFloatingBridge.FALLBACK_USER_ID,
            WidgetAndFloatingBridge.verifiedUserId(null, "uid_a", noAuth, true)
        )
    }

    // P3: MainActivity widget action needs the token.
    @Test
    fun widgetActionTokenVerified() {
        val token = OneCroreWidgetProvider.widgetActionToken(context)
        val good = Intent()
            .putExtra(
                OneCroreWidgetProvider.EXTRA_WIDGET_ACTION,
                OneCroreWidgetProvider.ACTION_WIDGET_OPEN_COUNTER
            )
            .putExtra(OneCroreWidgetProvider.EXTRA_WIDGET_TOKEN, token)
        assertEquals(
            OneCroreWidgetProvider.ACTION_WIDGET_OPEN_COUNTER,
            OneCroreWidgetProvider.verifiedWidgetAction(context, good)
        )
        val noToken = Intent().putExtra(
            OneCroreWidgetProvider.EXTRA_WIDGET_ACTION,
            OneCroreWidgetProvider.ACTION_WIDGET_ENABLE_FLOATING
        )
        assertNull(OneCroreWidgetProvider.verifiedWidgetAction(context, noToken))
        val wrongToken = Intent()
            .putExtra(
                OneCroreWidgetProvider.EXTRA_WIDGET_ACTION,
                OneCroreWidgetProvider.ACTION_WIDGET_ENABLE_FLOATING
            )
            .putExtra(OneCroreWidgetProvider.EXTRA_WIDGET_TOKEN, "wrong")
        assertNull(OneCroreWidgetProvider.verifiedWidgetAction(context, wrongToken))
    }

    // P3: conflict peek does not mark surfaced; mark does, once.
    @Test
    fun conflictPeekThenMarkSurfaced() {
        val uid = "r3a_conflict_user"
        val dateKey = "2026-12-14"
        context.getSharedPreferences("one_crore_manual_edit_conflicts", Context.MODE_PRIVATE)
            .edit().putLong("$uid|$dateKey", 900L).apply()
        val day = DailyCountEntity(
            userId = uid, dateKey = dateKey, count = 100L,
            pendingSync = true, isManualEdit = true, lastSyncedCount = 800L
        )
        val repository = repo()
        // record=false (transaction path): check only, nothing queued.
        assertTrue(repository.isManualEditConflicted(uid, day, 900L, record = false))
        assertTrue(repository.peekNewManualEditConflicts().isEmpty())
        // Recorded after commit: peek shows it without consuming.
        repository.recordManualEditConflicts(
            listOf(DuroodRepository.ManualEditConflict(dateKey, 100L, 900L, uid))
        )
        assertEquals(1, repository.peekNewManualEditConflicts().size)
        assertEquals(1, repository.peekNewManualEditConflicts().size)
        repository.markManualEditConflictsSurfaced(repository.peekNewManualEditConflicts())
        assertTrue(repository.peekNewManualEditConflicts().isEmpty())
        // Same cloud count never re-surfaces.
        assertTrue(repository.isManualEditConflicted(uid, day, 900L))
        assertTrue(repository.peekNewManualEditConflicts().isEmpty())
    }

    // P2-6/P3: generation bumps on stop; reminder slot validation.
    @Test
    fun floatingGenerationAndReminderSlots() {
        val before = FloatingCounterManager.generation
        FloatingCounterManager.stopFloatingButton(context)
        assertTrue(FloatingCounterManager.generation > before)
        assertFalse(FloatingCounterManager.state.value.isRunning)

        assertTrue(ReminderScheduler.isValidSlot(1))
        assertTrue(ReminderScheduler.isValidSlot(2))
        assertFalse(ReminderScheduler.isValidSlot(0))
        assertFalse(ReminderScheduler.isValidSlot(3))
        assertFalse(ReminderScheduler.isValidSlot(null))
    }
}
