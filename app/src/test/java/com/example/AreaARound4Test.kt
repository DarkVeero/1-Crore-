package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.BackupCodec
import com.example.data.DuroodRepository
import com.example.data.local.AppDatabase
import com.example.data.local.CustomCounterEntity
import com.example.data.local.DailyCountEntity
import com.example.data.local.UserProfileEntity
import com.example.floating.FloatingCounterManager
import com.example.widget.OneCroreWidgetProvider
import com.example.widget.WidgetAndFloatingBridge
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.LocalDate

// Round 4 Area A (counter/history/settings) regression tests.
@RunWith(RobolectricTestRunner::class)
class AreaARound4Test {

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

    // P2: compare-and-upsert compares the FULL row — a change that
    // keeps count+updatedAt identical (same-millisecond edit) blocks
    // the stale merge write for day, profile and counter alike.
    @Test
    fun compareUpsertFullFields() = runBlocking {
        val userId = "r4a_compare_user"
        val today = LocalDate.now().toString()
        val day = DailyCountEntity(
            userId = userId, dateKey = today, count = 100L,
            pendingSync = true, updatedAtMillis = 500L, dailyTarget = 2600,
            lastSyncedCount = 90L
        )
        db.dailyCountDao().upsertDay(day)
        // Same count + timestamp, different target: stale, must not land.
        assertFalse(
            db.dailyCountDao().upsertDayIfUnchanged(
                expected = day.copy(dailyTarget = 1000),
                entity = day.copy(count = 50L)
            )
        )
        assertEquals(100L, db.dailyCountDao().getDay(userId, today)!!.count)
        // Exact row: lands.
        assertTrue(
            db.dailyCountDao().upsertDayIfUnchanged(
                expected = day,
                entity = day.copy(count = 150L)
            )
        )

        val profile = UserProfileEntity(
            userId = userId, displayName = "New Name", dailyTarget = 2600,
            setupCompleted = true, pendingSync = true, updatedAtMillis = 500L
        )
        db.userProfileDao().upsertProfile(profile)
        assertFalse(
            db.userProfileDao().upsertProfileIfUnchanged(
                expected = profile.copy(displayName = "Old Name"),
                entity = profile.copy(displayName = "Cloud Name", pendingSync = false)
            )
        )
        assertEquals("New Name", db.userProfileDao().getProfile(userId)!!.displayName)
        // Compare-and-mark-synced: stale snapshot does not clear pending.
        assertFalse(
            db.userProfileDao().markProfileSyncedIfUnchanged(
                profile.copy(dailyTarget = 1000), syncedAt = 9_999L
            )
        )
        assertTrue(db.userProfileDao().getProfile(userId)!!.pendingSync)
        assertTrue(
            db.userProfileDao().markProfileSyncedIfUnchanged(profile, syncedAt = 9_999L)
        )
        val marked = db.userProfileDao().getProfile(userId)!!
        assertFalse(marked.pendingSync)
        assertEquals(9_999L, marked.lastSyncedAtMillis)

        val counter = CustomCounterEntity(
            id = "c1", userId = userId, name = "C", targetCount = 100L,
            currentCount = 10L, pendingSync = true, updatedAtMillis = 500L,
            lastSyncedCount = 10L
        )
        db.customCounterDao().upsertCounter(counter)
        // Only pendingSync/baseline differ: still stale.
        assertFalse(
            db.customCounterDao().upsertCounterIfUnchanged(
                expected = counter.copy(pendingSync = false, lastSyncedCount = 0L),
                entity = counter.copy(currentCount = 1L)
            )
        )
        assertEquals(10L, db.customCounterDao().getCounter("c1")!!.currentCount)
    }

    // P2: rebase after push keeps pendingSync when metadata changed
    // mid-push (day target / counter name), clears it when not.
    @Test
    fun rebaseKeepsPendingOnMetadataChange() = runBlocking {
        val userId = "r4a_rebase_user"
        val today = LocalDate.now().toString()
        // Snapshot was count=100 target=2600 updatedAt=500; a target
        // edit landed mid-push (target 3000, updatedAt 600), count
        // unchanged. Rebase to cloud 90 must keep pending.
        db.dailyCountDao().upsertDay(
            DailyCountEntity(
                userId = userId, dateKey = today, count = 100L,
                pendingSync = true, updatedAtMillis = 600L, dailyTarget = 3000,
                lastSyncedCount = 90L
            )
        )
        db.dailyCountDao().rebaseDayAfterPush(
            userId, today, snapshotCount = 100L, finalCount = 90L,
            snapshotUpdatedAtMillis = 500L, snapshotDailyTarget = 2600
        )
        val day = db.dailyCountDao().getDay(userId, today)!!
        assertEquals(90L, day.count)
        assertTrue("metadata edit must stay pending", day.pendingSync)
        assertEquals(3000, day.dailyTarget)

        // No metadata change: pending clears as before.
        db.dailyCountDao().upsertDay(
            DailyCountEntity(
                userId = userId, dateKey = today, count = 100L,
                pendingSync = true, updatedAtMillis = 500L, dailyTarget = 2600,
                lastSyncedCount = 90L
            )
        )
        db.dailyCountDao().rebaseDayAfterPush(
            userId, today, snapshotCount = 100L, finalCount = 90L,
            snapshotUpdatedAtMillis = 500L, snapshotDailyTarget = 2600
        )
        assertFalse(db.dailyCountDao().getDay(userId, today)!!.pendingSync)

        // Counter twin: rename mid-push keeps pending.
        db.customCounterDao().upsertCounter(
            CustomCounterEntity(
                id = "c1", userId = userId, name = "Renamed", targetCount = 100L,
                currentCount = 50L, pendingSync = true, updatedAtMillis = 600L,
                lastSyncedCount = 40L
            )
        )
        db.customCounterDao().rebaseCounterAfterPush(
            "c1", snapshotCount = 50L, finalCount = 40L,
            snapshotUpdatedAtMillis = 500L, snapshotName = "Old",
            snapshotTargetCount = 100L
        )
        val counter = db.customCounterDao().getCounter("c1")!!
        assertEquals(40L, counter.currentCount)
        assertTrue("rename must stay pending", counter.pendingSync)
        assertEquals("Renamed", counter.name)
    }

    // P2: manual counter edit conflict check, like days — cloud
    // moved since baseline rejects; re-edit re-bases.
    @Test
    fun manualCounterConflictAndRebase() = runBlocking {
        val userId = "r4a_counter_conflict"
        val counter = CustomCounterEntity(
            id = "c1", userId = userId, name = "Zikr", targetCount = 1000L,
            currentCount = 600L, pendingSync = true, isManualEdit = true,
            lastSyncedCount = 500L
        )
        db.customCounterDao().upsertCounter(counter)
        val repository = repo()
        // Cloud still at baseline: no conflict.
        assertFalse(repository.isManualCounterConflicted(userId, counter, 500L))
        // Cloud moved (another phone pushed 550): conflict, recorded
        // with the counter name as label.
        assertTrue(repository.isManualCounterConflicted(userId, counter, 550L))
        val conflicts = repository.peekNewManualEditConflicts()
        assertEquals(1, conflicts.size)
        assertEquals("Zikr", conflicts[0].label)
        assertEquals(550L, conflicts[0].cloudCount)
        // Block persists even if cloud returns to baseline.
        assertTrue(repository.isManualCounterConflicted(userId, counter, 500L))
        // Re-editing the counter re-bases to the blocked cloud count.
        repository.adjustCustomCounter(userId, "c1", 10L)
        val rebased = db.customCounterDao().getCounter("c1")!!
        assertEquals(610L, rebased.currentCount)
        assertEquals(550L, rebased.lastSyncedCount)
        assertFalse(
            repository.isManualCounterConflicted(userId, rebased, 550L, record = false)
        )
        // No baseline (never pushed): never a conflict.
        assertFalse(
            repository.isManualCounterConflicted(
                userId, counter.copy(id = "c2", lastSyncedCount = -1L), 999L,
                record = false
            )
        )
    }

    // P2/P3: backup future-timestamp allowance (+7d, cloud-aligned)
    // and date timezone allowance (+2d).
    @Test
    fun backupFutureAllowances() {
        val now = System.currentTimeMillis()
        val today = LocalDate.now().toString()
        // Day stamped 3 days in the future (clock-ahead device):
        // export must succeed and round-trip.
        val futureStamped = BackupCodec.encode(
            null,
            listOf(
                DailyCountEntity(
                    userId = "u", dateKey = today, count = 5L,
                    updatedAtMillis = now + 3L * 24 * 3600 * 1000
                )
            )
        )
        BackupCodec.verifyBackupRoundTrip(futureStamped).getOrThrow()
        // Beyond +7d: still rejected loudly.
        try {
            BackupCodec.encode(
                null,
                listOf(
                    DailyCountEntity(
                        userId = "u", dateKey = today, count = 5L,
                        updatedAtMillis = now + 8L * 24 * 3600 * 1000
                    )
                )
            )
            fail("encode beyond +7d should throw")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains(today))
        }
        // Tomorrow / +2d dates decode (timezone-ahead backup); +3d drops.
        val tomorrow = LocalDate.now().plusDays(1).toString()
        val plusTwo = LocalDate.now().plusDays(2).toString()
        val plusThree = LocalDate.now().plusDays(3).toString()
        val payload = BackupCodec.decode(
            """{"app":"1 Crore","dailyCounts":[
                {"dateKey":"$tomorrow","count":1},
                {"dateKey":"$plusTwo","count":2},
                {"dateKey":"$plusThree","count":3}]}"""
        )
        assertEquals(2, payload.days.size)
        assertEquals(1, payload.droppedDays)
        assertTrue(BackupCodec.isAllowedMillis(now + BackupCodec.FUTURE_MILLIS_ALLOWANCE, now))
        assertFalse(
            BackupCodec.isAllowedMillis(now + BackupCodec.FUTURE_MILLIS_ALLOWANCE + 1L, now)
        )
    }

    // P3: empty backup does not complete setup. P2: restore keeps
    // the backup's timestamps, not restore-time now.
    @Test
    fun emptyBackupNoSetupAndRestorePreservesBackupTime() = runBlocking {
        val userId = "r4a_restore_user"
        val repository = repo()
        val empty = repository.restoreBackupJson(
            userId, """{"app":"1 Crore","version":2,"dailyCounts":[],"customCounters":[]}"""
        )
        assertTrue(empty.isFailure)
        assertNull(
            "empty backup must not create a setup-complete profile",
            db.userProfileDao().getProfile(userId)
        )

        val exported = System.currentTimeMillis() - 86_400_000L
        val dayTime = exported - 3_600_000L
        val today = LocalDate.now().toString()
        val backup = """
            {"app":"1 Crore","version":2,"exportedAtMillis":$exported,
             "profile":{"displayName":"A","dailyTarget":2600,
               "startedAtMillis":${exported - 86_400_000L}},
             "dailyCounts":[{"dateKey":"$today","count":600,
               "updatedAtMillis":$dayTime,"lastSyncedCount":600}],
             "customCounters":[{"id":"c1","name":"C","targetCount":1000,
               "currentCount":90,"lastSyncedCount":90,
               "updatedAtMillis":$dayTime}]}
        """.trimIndent()
        repository.restoreBackupJson(userId, backup).getOrThrow()
        val profile = db.userProfileDao().getProfile(userId)!!
        assertTrue(profile.setupCompleted)
        assertEquals("profile keeps backup time", exported, profile.updatedAtMillis)
        // Row stamp is the newest backup evidence
        // (export time), never restore-time now.
        assertEquals(
            "day keeps backup time", exported,
            db.dailyCountDao().getDay(userId, today)!!.updatedAtMillis
        )
        assertEquals(
            "counter keeps backup time", exported,
            db.customCounterDao().getCounter("c1")!!.updatedAtMillis
        )
    }

    // P3: logging a past date stamps the target in force now.
    @Test
    fun logPastDateStampsTarget() = runBlocking {
        val userId = "r4a_log_user"
        db.userProfileDao().upsertProfile(
            UserProfileEntity(
                userId = userId, displayName = "A", dailyTarget = 3100,
                setupCompleted = true
            )
        )
        val past = LocalDate.now().minusDays(3).toString()
        repo().adjustDayCount(userId, past, 500L)
        assertEquals(3100, db.dailyCountDao().getDay(userId, past)!!.dailyTarget)
        val past2 = LocalDate.now().minusDays(4).toString()
        repo().setDayCount(userId, past2, 700L)
        assertEquals(3100, db.dailyCountDao().getDay(userId, past2)!!.dailyTarget)
        // An existing recorded target is never overwritten.
        repo().adjustDayCount(userId, past, 10L)
        assertEquals(3100, db.dailyCountDao().getDay(userId, past)!!.dailyTarget)
    }

    // P2: export snapshot contains profile+days+counters together.
    // P1: delete entry point runs (fails cleanly signed-out here).
    @Test
    fun exportSnapshotAndDeleteEntry() = runBlocking {
        val userId = "r4a_export_user"
        val today = LocalDate.now().toString()
        db.userProfileDao().upsertProfile(
            UserProfileEntity(
                userId = userId, displayName = "A", dailyTarget = 2600,
                setupCompleted = true, startedAtMillis = 1_700_000_000_000L
            )
        )
        db.dailyCountDao().upsertDay(
            DailyCountEntity(userId = userId, dateKey = today, count = 42L)
        )
        db.customCounterDao().upsertCounter(
            CustomCounterEntity(
                id = "c1", userId = userId, name = "C", targetCount = 100L,
                currentCount = 7L
            )
        )
        val json = repo().exportBackupJson(userId)
        val payload = BackupCodec.decode(json)
        assertEquals("A", payload.displayName)
        assertEquals(listOf(today to 42L), payload.days)
        assertEquals(1, payload.customCounters.size)

        // Signed out in this test: delete fails visibly, never crashes,
        // and local data is untouched.
        val deleteResult = repo().deleteAllUserData(userId)
        assertTrue(deleteResult.isFailure)
        assertEquals(42L, db.dailyCountDao().getDay(userId, today)!!.count)
    }

    // P3: each widget build is its own RemoteViews instance.
    @Test
    fun widgetViewsIdentity() {
        val first = OneCroreWidgetProvider.buildRemoteViews(context, 1L, 2L, false)
        val second = OneCroreWidgetProvider.buildRemoteViews(context, 1L, 2L, false)
        assertNotSame(first, second)
    }
}
