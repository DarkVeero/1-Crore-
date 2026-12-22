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
import com.example.ui.MainUiState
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
import java.io.ByteArrayInputStream
import java.time.LocalDate

// Round 2 Area A (counter/history/settings) regression tests.
@RunWith(RobolectricTestRunner::class)
class AreaARound2Test {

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

    // P1-1: rename/target-only must not mark a manual count edit;
    // a real count change must; a same-count save preserves a
    // manual flag already pending.
    @Test
    fun customRenameTargetOnlyDoesNotMarkManualEdit() = runBlocking {
        val userId = "r2a_meta_user"
        val dao = db.customCounterDao()
        dao.upsertCounter(
            CustomCounterEntity(
                id = "c1", userId = userId, name = "Old", targetCount = 100L,
                currentCount = 50L, pendingSync = false, isManualEdit = false,
                lastSyncedCount = 50L
            )
        )
        dao.updateCounterMeta(userId, "c1", "New", 200L, 1_000L)
        var row = dao.getCounter("c1")!!
        assertEquals("New", row.name)
        assertEquals(200L, row.targetCount)
        assertFalse("rename/target-only marked manual", row.isManualEdit)
        assertTrue(row.pendingSync)

        // Same-count details save: still not manual.
        dao.updateCounterDetails(userId, "c1", "New", 200L, 50L, 2_000L)
        assertFalse(dao.getCounter("c1")!!.isManualEdit)

        // Count change: manual.
        dao.updateCounterDetails(userId, "c1", "New", 200L, 40L, 3_000L)
        assertTrue(dao.getCounter("c1")!!.isManualEdit)

        // Rename after a manual edit keeps the flag pending.
        dao.updateCounterMeta(userId, "c1", "Renamed", 300L, 4_000L)
        row = dao.getCounter("c1")!!
        assertTrue("pending manual flag dropped by rename", row.isManualEdit)
        assertEquals(40L, row.currentCount)
    }

    // P1-3 + P3-15: restore preserves baseline/manual; deleted and
    // other-user counters are skipped and counted.
    @Test
    fun restorePreservesBaselineAndManualAndSkipsForeignCounters() = runBlocking {
        val userId = "r2a_restore_user"
        val today = LocalDate.now().toString()
        db.userProfileDao().upsertProfile(
            UserProfileEntity(userId = userId, displayName = "A", setupCompleted = true)
        )
        db.dailyCountDao().upsertDay(
            DailyCountEntity(
                userId = userId, dateKey = today, count = 500L,
                pendingSync = true, isManualEdit = true, lastSyncedCount = 450L,
                updatedAtMillis = 1_700_000_000_000L
            )
        )
        db.customCounterDao().upsertCounter(
            CustomCounterEntity(
                id = "keep", userId = userId, name = "Keep", targetCount = 100L,
                currentCount = 80L, pendingSync = true, isManualEdit = true,
                lastSyncedCount = 70L,
                // Triage A (round-2): explicit old stamp
                // like the day row — the entity default
                // (now) is NEWER than the backup stamp,
                // so the reduction guard correctly kept
                // the local 80 over the backup 90.
                updatedAtMillis = 1_700_000_000_000L
            )
        )
        db.customCounterDao().upsertCounter(
            CustomCounterEntity(
                id = "gone", userId = userId, name = "Gone", targetCount = 100L,
                currentCount = 5L, isDeleted = true
            )
        )
        db.customCounterDao().upsertCounter(
            CustomCounterEntity(
                id = "foreign", userId = "someone_else", name = "Foreign",
                targetCount = 100L, currentCount = 9L
            )
        )
        // Round 6 reduction guard: a stamp-less backup
        // keeps the local manual edit. Carry newer
        // backup evidence so the restore applies.
        val exportedAt = System.currentTimeMillis()
        val backup = """
            {"app":"1 Crore","version":2,"exportedAtMillis":$exportedAt,
             "dailyCounts":[{"dateKey":"$today","count":600,
               "updatedAtMillis":${exportedAt - 1000}}],
             "customCounters":[
               {"id":"keep","name":"Keep","targetCount":100,"currentCount":90,
                "updatedAtMillis":${exportedAt - 1000}},
               {"id":"gone","name":"Gone","targetCount":100,"currentCount":5},
               {"id":"foreign","name":"Foreign","targetCount":100,"currentCount":99}
             ]}
        """.trimIndent()
        val outcome = repo().restoreBackupJson(userId, backup).getOrThrow()

        val day = db.dailyCountDao().getDay(userId, today)!!
        assertEquals(600L, day.count)
        assertEquals("baseline reset by restore", 450L, day.lastSyncedCount)
        assertTrue("manual flag reset by restore", day.isManualEdit)

        val keep = db.customCounterDao().getCounter("keep")!!
        assertEquals(90L, keep.currentCount)
        assertEquals(70L, keep.lastSyncedCount)
        assertTrue(keep.isManualEdit)

        // Deleted stays deleted; foreign row not stolen.
        assertTrue(db.customCounterDao().getCounter("gone")!!.isDeleted)
        val foreign = db.customCounterDao().getCounter("foreign")!!
        assertEquals("someone_else", foreign.userId)
        assertEquals(9L, foreign.currentCount)
        assertEquals("deleted+foreign counted skipped", 2, outcome.skippedEntries)
    }

    // P2-4: a prefs block recorded by a background instance still
    // surfaces once in a fresh instance, then not again for the
    // same cloud count; a further cloud move surfaces again.
    @Test
    fun manualConflictSurfacesOnceAcrossInstances() {
        val uid = "r2a_conflict_user"
        val dateKey = "2026-12-14"
        // Background instance recorded the block in prefs only.
        context.getSharedPreferences("one_crore_manual_edit_conflicts", Context.MODE_PRIVATE)
            .edit().putLong("$uid|$dateKey", 900L).apply()
        val day = DailyCountEntity(
            userId = uid, dateKey = dateKey, count = 100L,
            pendingSync = true, isManualEdit = true, lastSyncedCount = 800L
        )
        val foreground = repo()
        assertTrue(foreground.isManualEditConflicted(uid, day, 900L))
        val drained = foreground.takeNewManualEditConflicts()
        assertEquals(1, drained.size)
        assertEquals(dateKey, drained[0].dateKey)
        assertEquals(900L, drained[0].cloudCount)

        // Same block, same cloud count: blocked but not re-told.
        assertTrue(foreground.isManualEditConflicted(uid, day, 900L))
        assertTrue(foreground.takeNewManualEditConflicts().isEmpty())

        // Cloud moved again: told again with the new count.
        assertTrue(foreground.isManualEditConflicted(uid, day, 950L))
        val again = foreground.takeNewManualEditConflicts()
        assertEquals(1, again.size)
        assertEquals(950L, again[0].cloudCount)
    }

    // P3-9: codec duplicates are not "skipped", long ids and
    // ancient dates are dropped, export of >100M / future fails
    // loudly, bounded read caps size.
    @Test
    fun backupCodecDupIdAncientExportAndBoundedRead() {
        val today = LocalDate.now().toString()
        val longId = "a".repeat(200)
        val payload = BackupCodec.decode(
            """
            {"app":"1 Crore",
             "dailyCounts":[
               {"dateKey":"$today","count":10},
               {"dateKey":"$today","count":25},
               {"dateKey":"0001-01-01","count":5},
               {"dateKey":"not-a-date","count":5}
             ],
             "customCounters":[
               {"id":"dup","name":"D","targetCount":10,"currentCount":3},
               {"id":"dup","name":"D","targetCount":10,"currentCount":7},
               {"id":"$longId","name":"L","targetCount":10,"currentCount":1}
             ]}
            """.trimIndent()
        )
        assertEquals(listOf(today to 25L), payload.days)
        assertEquals("only invalid days dropped", 2, payload.droppedDays)
        assertEquals(1, payload.customCounters.size)
        assertEquals(7L, payload.customCounters[0].currentCount)
        assertEquals("only the long-id counter dropped", 1, payload.droppedCounters)

        // Export >100M: loud failure naming the row, not silent drop.
        try {
            BackupCodec.encode(
                null,
                listOf(DailyCountEntity(userId = "u", dateKey = today, count = 100_000_001L))
            )
            fail("encode of >100M day should throw")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains(today))
        }
        // Export future day beyond the +2d timezone
        // allowance: Round 46 partitions invalid-
        // identity rows out counted (kept on phone,
        // warned) instead of failing the whole export.
        val future = LocalDate.now().plusDays(3).toString()
        val futureOutcome = BackupCodec.encodeWithOutcome(
            null,
            listOf(DailyCountEntity(userId = "u", dateKey = future, count = 5L))
        )
        assertEquals(1, futureOutcome.skippedInvalidDays)
        assertFalse(futureOutcome.json.contains(future))

        // Bounded read.
        val small = BackupCodec.readBackupTextBounded(
            ByteArrayInputStream("hello".toByteArray(Charsets.UTF_8))
        )
        assertEquals("hello", small)
        try {
            BackupCodec.readBackupTextBounded(
                ByteArrayInputStream(ByteArray(BackupCodec.MAX_BACKUP_BYTES + 1))
            )
            fail("oversized backup should throw")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message!!.contains("too large"))
        }
    }

    // P3-9: cloud counts are capped entering Room.
    // Round 43 Area A F2 supersedes "a tap never
    // lowers over-cap": display already judged the
    // row as 100M, so a tap heals it to 100M (added
    // 0) and it becomes exportable again.
    @Test
    fun cloudCountCapAndTapNeverLowers() = runBlocking {
        val resolvedDay = DuroodRepository.resolveDailyCountConflict(
            uid = "u", dateKey = "2026-12-14", todayDateKey = "2026-12-15",
            local = null, cloudCount = 999_999_999L, cloudUpdatedAtMillis = 1L
        )
        assertEquals(100_000_000L, resolvedDay.count)
        assertEquals(100_000_000L, resolvedDay.lastSyncedCount)

        val local = CustomCounterEntity(
            id = "c", userId = "u", name = "C", targetCount = 10L, currentCount = 5L
        )
        val resolvedCounter = DuroodRepository.resolveCustomCounterCount(
            local = local, cloudCount = 999_999_999L, cloudUpdatedAtMillis = 1L
        )
        assertEquals(100_000_000L, resolvedCounter.count)

        val userId = "r2a_cap_user"
        val today = LocalDate.now().toString()
        db.dailyCountDao().upsertDay(
            DailyCountEntity(userId = userId, dateKey = today, count = 150_000_000L)
        )
        assertEquals(
            0L,
            db.dailyCountDao().incrementDay(userId, today, 1L, System.currentTimeMillis())
        )
        assertEquals(
            "tap did not heal an over-cap day to the displayed cap",
            100_000_000L, db.dailyCountDao().getDay(userId, today)!!.count
        )
        db.customCounterDao().upsertCounter(
            CustomCounterEntity(
                id = "big", userId = userId, name = "Big", targetCount = 10L,
                currentCount = 150_000_000L
            )
        )
        assertEquals(
            0L,
            db.customCounterDao().incrementCounter(userId, "big", 1L, System.currentTimeMillis())
        )
        assertEquals(
            "tap did not heal an over-cap counter to the displayed cap",
            100_000_000L, db.customCounterDao().getCounter("big")!!.currentCount
        )
    }

    // P3-10: atomic compare-and-clear / adopt only land on the
    // exact snapshot row.
    @Test
    fun atomicReconcileQueriesGuardOnSnapshot() = runBlocking {
        val userId = "r2a_atomic_user"
        val today = LocalDate.now().toString()
        db.dailyCountDao().upsertDay(
            DailyCountEntity(
                userId = userId, dateKey = today, count = 100L,
                pendingSync = true, isManualEdit = true, updatedAtMillis = 500L
            )
        )
        // Changed row (count moved): clear must not land.
        assertEquals(
            0,
            db.dailyCountDao().markDaySyncedIfUnchangedAnyManual(userId, today, 99L, 500L, 99L)
        )
        assertTrue(db.dailyCountDao().getDay(userId, today)!!.pendingSync)
        // Exact manual snapshot: clears with baseline.
        assertEquals(
            1,
            db.dailyCountDao().markDaySyncedIfUnchangedAnyManual(userId, today, 100L, 500L, 100L)
        )
        val day = db.dailyCountDao().getDay(userId, today)!!
        assertFalse(day.pendingSync)
        assertFalse(day.isManualEdit)
        assertEquals(100L, day.lastSyncedCount)

        db.customCounterDao().upsertCounter(
            CustomCounterEntity(
                id = "ac", userId = userId, name = "AC", targetCount = 10L,
                currentCount = 10L, pendingSync = true, updatedAtMillis = 700L
            )
        )
        assertEquals(
            0,
            db.customCounterDao().adoptCloudCounterCountIfUnchanged("ac", 9L, 700L, 50L, 800L)
        )
        assertEquals(10L, db.customCounterDao().getCounter("ac")!!.currentCount)
        assertEquals(
            1,
            db.customCounterDao().adoptCloudCounterCountIfUnchanged("ac", 10L, 700L, 50L, 800L)
        )
        val counter = db.customCounterDao().getCounter("ac")!!
        assertEquals(50L, counter.currentCount)
        assertFalse(counter.pendingSync)
        assertEquals(50L, counter.lastSyncedCount)
    }

    // P2-6: cache/push keyed by user — wrong-user cache refused,
    // sign-out then sign-in shows nothing of the previous user.
    @Test
    fun widgetCacheRefusesWrongUser() {
        // Triage C: Round 3 guard refuses caching when
        // FirebaseAuth is initialized with no user.
        // This test exercises the stored-identity path.
        FirebaseApp.getApps(context).forEach { it.delete() }
        val userA = "r2a_widget_a"
        val userB = "r2a_widget_b"
        WidgetAndFloatingBridge.setActiveUserId(context, userA)
        WidgetAndFloatingBridge.cacheLatestCounts(context, 10L, 100L, userId = userA)
        assertEquals(10L to 100L, WidgetAndFloatingBridge.getCachedCounts(context))

        // Switch: B inherits nothing; A's late cache write is refused.
        WidgetAndFloatingBridge.setActiveUserId(context, userB)
        assertEquals(0L to 0L, WidgetAndFloatingBridge.getCachedCounts(context))
        WidgetAndFloatingBridge.cacheLatestCounts(context, 10L, 100L, userId = userA)
        assertEquals(0L to 0L, WidgetAndFloatingBridge.getCachedCounts(context))
        OneCroreWidgetProvider.updateAllWidgetsWithCounts(context, 10L, 100L, userId = userA)
        assertEquals(0L to 0L, WidgetAndFloatingBridge.getCachedCounts(context))

        // B's own counts cache and render.
        WidgetAndFloatingBridge.cacheLatestCounts(context, 3L, 30L, userId = userB)
        assertEquals(3L to 30L, WidgetAndFloatingBridge.getCachedCounts(context))

        // Sign-out: nothing renders, nothing caches.
        WidgetAndFloatingBridge.setActiveUserId(context, null)
        assertEquals(0L to 0L, WidgetAndFloatingBridge.getCachedCounts(context))
        WidgetAndFloatingBridge.cacheLatestCounts(context, 3L, 30L, userId = userB)
        WidgetAndFloatingBridge.setActiveUserId(context, userB)
        assertEquals(0L to 0L, WidgetAndFloatingBridge.getCachedCounts(context))
    }

    // P3-15: widget action extra whitelist + receiver token guard.
    @Test
    fun widgetExtraGuard() {
        assertEquals(
            OneCroreWidgetProvider.ACTION_WIDGET_OPEN_COUNTER,
            OneCroreWidgetProvider.sanitizeWidgetAction(
                OneCroreWidgetProvider.ACTION_WIDGET_OPEN_COUNTER
            )
        )
        assertNull(OneCroreWidgetProvider.sanitizeWidgetAction("evil_action"))
        assertNull(OneCroreWidgetProvider.sanitizeWidgetAction(null))

        // A tokenless broadcast must not toggle the floating pill.
        val provider = OneCroreWidgetProvider()
        provider.onReceive(
            context,
            Intent(OneCroreWidgetProvider.ACTION_WIDGET_ENABLE_FLOATING_BROADCAST)
        )
        assertFalse(FloatingCounterManager.isRunning(context))
        provider.onReceive(
            context,
            Intent(OneCroreWidgetProvider.ACTION_WIDGET_ENABLE_FLOATING_BROADCAST)
                .putExtra(OneCroreWidgetProvider.EXTRA_WIDGET_TOKEN, "wrong-token")
        )
        assertFalse(FloatingCounterManager.isRunning(context))
    }

    // P3-15: tap after stop is refused and writes nothing.
    @Test
    fun floatingTapAfterStopRefused() = runBlocking {
        val userId = "r2a_float_user"
        WidgetAndFloatingBridge.setActiveUserId(context, userId)
        db.userProfileDao().upsertProfile(
            UserProfileEntity(userId = userId, displayName = "F", setupCompleted = true)
        )
        assertFalse(FloatingCounterManager.state.value.isRunning)
        val (session, snapshot) = FloatingCounterManager.onFloatingButtonTapped(
            context = context, db = db, userIdOverride = userId
        )
        assertFalse(snapshot.accepted)
        assertEquals(0L, session)
        assertNull(db.dailyCountDao().getDay(userId, LocalDate.now().toString()))
    }

    // P3-11: streak judged by each day's own recorded target.
    @Test
    fun streakUsesPerDayTarget() {
        val today = LocalDate.of(2026, 12, 15)
        val profile = UserProfileEntity(
            userId = "u", displayName = "U", dailyTarget = 2600, setupCompleted = true
        )
        // Earned at the old 100/day target; profile now says 2600.
        val days = (0L..2L).map { back ->
            DailyCountEntity(
                userId = "u",
                dateKey = today.minusDays(back).toString(),
                count = 150L,
                dailyTarget = 100
            )
        }
        val state = MainUiState(profile = profile, allDays = days, currentDate = today)
        assertEquals(3, state.currentStreak)

        // Lowering today's target must not invent a streak for days
        // recorded against a higher target they missed.
        val missed = (0L..2L).map { back ->
            DailyCountEntity(
                userId = "u",
                dateKey = today.minusDays(back).toString(),
                count = 150L,
                dailyTarget = 2600
            )
        }
        val lowProfile = profile.copy(dailyTarget = 100)
        val state2 = MainUiState(profile = lowProfile, allDays = missed, currentDate = today)
        assertEquals(0, state2.currentStreak)
    }

    // P3-14: formatNumber is safe under concurrent use.
    @Test
    fun formatNumberConcurrent() {
        val threads = (1..8).map {
            Thread {
                repeat(2_000) {
                    assertEquals("1,234,567", com.example.ui.components.formatNumber(1_234_567L))
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
    }
}
