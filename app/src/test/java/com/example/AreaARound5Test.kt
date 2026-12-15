package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.DuroodRepository
import com.example.data.local.AppDatabase
import com.example.data.local.CustomCounterEntity
import com.example.data.local.DailyCountEntity
import com.example.data.local.UserProfileEntity
import com.example.widget.OneCroreWidgetProvider
import com.example.widget.WidgetAndFloatingBridge
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.LocalDate
import java.util.concurrent.Callable
import java.util.concurrent.Executors

// Round 5 Area A (counter/history/settings) regression tests.
@RunWith(RobolectricTestRunner::class)
class AreaARound5Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        if (FirebaseApp.getApps(context).isEmpty()) {
            FirebaseApp.initializeApp(context)
        }
        WidgetAndFloatingBridge.resetForTest(context)
        context.getSharedPreferences("one_crore_manual_edit_conflicts", Context.MODE_PRIVATE)
            .edit().clear().commit()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        WidgetAndFloatingBridge.resetForTest(context)
        db.close()
    }

    private fun repo() = DuroodRepository(
        localDb = db,
        firestore = FirebaseFirestore.getInstance(),
        auth = FirebaseAuth.getInstance(),
        appContext = context
    )

    // P2: a pending day-target-only change must stay pending
    // through the merge (count == baseline == cloud), today and
    // past alike; a non-pending row still clears.
    @Test
    fun metadataPendingDayTargetSurvivesMerge() {
        val today = LocalDate.now().toString()
        val past = LocalDate.now().minusDays(2).toString()
        for (dateKey in listOf(today, past)) {
            val local = DailyCountEntity(
                userId = "u", dateKey = dateKey, count = 100L,
                pendingSync = true, updatedAtMillis = 500L,
                dailyTarget = 3100, lastSyncedCount = 100L,
                // Round 6: metadata-pending is its own flag.
                metadataPendingSync = true
            )
            val resolved = DuroodRepository.resolveDailyCountConflict(
                uid = "u", dateKey = dateKey, todayDateKey = today,
                local = local, cloudCount = 100L,
                cloudUpdatedAtMillis = 400L, cloudDailyTarget = 2600
            )
            assertTrue(
                "pending target must upload ($dateKey)",
                resolved.pendingSync
            )
            assertEquals(3100, resolved.dailyTarget)
            // Same target as cloud: nothing to upload, clears.
            val settled = DuroodRepository.resolveDailyCountConflict(
                uid = "u", dateKey = dateKey, todayDateKey = today,
                local = local, cloudCount = 100L,
                cloudUpdatedAtMillis = 400L, cloudDailyTarget = 3100
            )
            assertFalse(settled.pendingSync)
        }
    }

    // P2: pending counter metadata never loses the merge; cloud
    // metadata wins only over a non-pending row changed since
    // the last sync.
    @Test
    fun metadataPendingCounterRenameWinsMerge() {
        assertFalse(
            DuroodRepository.preferCloudCounterMetadata(
                localMetadataPending = true,
                cloudUpdatedMillis = 9_999L, lastSyncedAtMillis = 100L
            )
        )
        assertTrue(
            DuroodRepository.preferCloudCounterMetadata(
                localMetadataPending = false,
                cloudUpdatedMillis = 9_999L, lastSyncedAtMillis = 100L
            )
        )
        assertFalse(
            DuroodRepository.preferCloudCounterMetadata(
                localMetadataPending = false,
                cloudUpdatedMillis = 50L, lastSyncedAtMillis = 100L
            )
        )
    }

    // P2: same-millisecond metadata edits block the
    // compare-and-clear (day target / counter name+target).
    @Test
    fun metadataGuardBlocksCompareAndClear() = runBlocking {
        val userId = "r5a_guard_user"
        val today = LocalDate.now().toString()
        db.dailyCountDao().upsertDay(
            DailyCountEntity(
                userId = userId, dateKey = today, count = 100L,
                pendingSync = true, updatedAtMillis = 500L,
                dailyTarget = 3100, lastSyncedCount = 100L,
                // Round 6: metadata-pending is its own flag.
                metadataPendingSync = true
            )
        )
        // Snapshot had target 2600; the row now carries 3100 with
        // identical count+timestamp — must not clear.
        assertEquals(
            0,
            db.dailyCountDao().markDaySyncedIfUnchangedWithBaseline(
                userId, today, 100L, 500L, 100L, dailyTarget = 2600
            )
        )
        assertTrue(db.dailyCountDao().getDay(userId, today)!!.pendingSync)
        assertEquals(
            1,
            db.dailyCountDao().markDaySyncedIfUnchangedWithBaseline(
                userId, today, 100L, 500L, 100L, dailyTarget = 3100
            )
        )

        db.customCounterDao().upsertCounter(
            CustomCounterEntity(
                id = "c1", userId = userId, name = "Renamed",
                targetCount = 200L, currentCount = 10L,
                pendingSync = true, updatedAtMillis = 500L,
                lastSyncedCount = 10L
            )
        )
        assertEquals(
            0,
            db.customCounterDao().markCounterSyncedIfUnchangedWithBaseline(
                "c1", 10L, 500L, 10L, name = "Old", targetCount = 100L
            )
        )
        assertTrue(db.customCounterDao().getCounter("c1")!!.pendingSync)
        assertEquals(
            1,
            db.customCounterDao().markCounterSyncedIfUnchangedWithBaseline(
                "c1", 10L, 500L, 10L, name = "Renamed", targetCount = 200L
            )
        )
    }

    // P2: manual conflict where cloud == local is applied, not
    // blocked — and the stale block/queue clears. Counter
    // meta-only re-edit re-bases a blocked counter.
    @Test
    fun manualConflictCloudEqualsLocalAppliedAndMetaRebase() = runBlocking {
        val userId = "r5a_conflict_user"
        val repository = repo()
        val today = LocalDate.now().toString()
        val day = DailyCountEntity(
            userId = userId, dateKey = today, count = 300L,
            pendingSync = true, isManualEdit = true,
            updatedAtMillis = 500L, lastSyncedCount = 200L
        )
        db.dailyCountDao().upsertDay(day)
        // Cloud moved since baseline: conflict, recorded.
        assertTrue(repository.isManualEditConflicted(userId, day, 500L))
        assertEquals(1, repository.peekNewManualEditConflicts().size)
        // Cloud now equals the manual edit: applied, block and
        // queued message clear.
        assertFalse(repository.isManualEditConflicted(userId, day, 300L))
        assertTrue(repository.peekNewManualEditConflicts().isEmpty())

        val counter = CustomCounterEntity(
            id = "c1", userId = userId, name = "Zikr", targetCount = 1000L,
            currentCount = 600L, pendingSync = true, isManualEdit = true,
            updatedAtMillis = 500L, lastSyncedCount = 500L
        )
        db.customCounterDao().upsertCounter(counter)
        assertTrue(repository.isManualCounterConflicted(userId, counter, 550L))
        assertFalse(repository.isManualCounterConflicted(userId, counter, 600L))
        // Block again, then a meta-only re-edit (the dialog's
        // same-count re-assert path) re-bases to the blocked
        // cloud count.
        assertTrue(repository.isManualCounterConflicted(userId, counter, 550L))
        repository.updateCustomCounterMeta(userId, "c1", "Zikr", 1000L)
        val rebased = db.customCounterDao().getCounter("c1")!!
        assertEquals(550L, rebased.lastSyncedCount)
        assertFalse(
            repository.isManualCounterConflicted(userId, rebased, 550L, record = false)
        )
    }

    // P2: profile field updates touch only their own fields;
    // insert-if-absent never overwrites an existing profile.
    @Test
    fun profileFieldAtomicUpdates() = runBlocking {
        val userId = "r5a_profile_user"
        val repository = repo()
        db.userProfileDao().upsertProfile(
            UserProfileEntity(
                userId = userId, displayName = "A", dailyTarget = 2600,
                setupCompleted = true, reminder1Hour = 18,
                startedAtMillis = 1_700_000_000_000L,
                lastSyncedAtMillis = 123L, pendingSync = false,
                updatedAtMillis = 500L
            )
        )
        repository.updatePlan(userId, 3100)
        var profile = db.userProfileDao().getProfile(userId)!!
        assertEquals(3100, profile.dailyTarget)
        assertEquals("A", profile.displayName)
        assertEquals(18, profile.reminder1Hour)
        assertEquals(1_700_000_000_000L, profile.startedAtMillis)
        assertEquals(123L, profile.lastSyncedAtMillis)
        assertTrue(profile.pendingSync)

        repository.updateDisplayName(userId, "B")
        repository.updateReminders(userId, false, 7, 30, 20, 45)
        profile = db.userProfileDao().getProfile(userId)!!
        assertEquals("B", profile.displayName)
        assertEquals(3100, profile.dailyTarget)
        assertFalse(profile.remindersEnabled)
        assertEquals(7, profile.reminder1Hour)
        assertEquals(45, profile.reminder2Minute)

        // ensureLocalProfile must not reset the edited profile.
        repository.ensureLocalProfile(userId, "Friend")
        profile = db.userProfileDao().getProfile(userId)!!
        assertEquals("B", profile.displayName)
        assertEquals(3100, profile.dailyTarget)
        assertTrue(profile.setupCompleted)
    }

    // P3: groups-only backup restores groups without completing
    // setup; a day without its own target falls back to the
    // backup profile's target.
    @Test
    fun groupsOnlyBackupNoSetupAndRestoreTargetFallback() = runBlocking {
        val userId = "r5a_groups_user"
        val repository = repo()
        val groupsOnly = """
            {"app":"1 Crore","version":2,
             "groups":[{"id":"g1","name":"G"}]}
        """.trimIndent()
        val outcome = repository.restoreBackupJson(userId, groupsOnly).getOrThrow()
        assertEquals(1, outcome.groupsJson.size)
        val profile = db.userProfileDao().getProfile(userId)
        assertTrue(
            "groups-only restore must not complete setup",
            profile == null || !profile.setupCompleted
        )

        val today = LocalDate.now().toString()
        val backup = """
            {"app":"1 Crore","version":2,
             "profile":{"displayName":"A","dailyTarget":3100},
             "dailyCounts":[{"dateKey":"$today","count":600,
               "lastSyncedCount":600}]}
        """.trimIndent()
        repository.restoreBackupJson(userId, backup).getOrThrow()
        assertEquals(
            "day target falls back to backup profile target",
            3100,
            db.dailyCountDao().getDay(userId, today)!!.dailyTarget
        )
        assertTrue(db.userProfileDao().getProfile(userId)!!.setupCompleted)
    }

    // P3: concurrent first token calls all return the SAME token.
    @Test
    fun widgetTokenConcurrentSame() {
        context.getSharedPreferences("one_crore_widget_token_prefs", Context.MODE_PRIVATE)
            .edit().clear().commit()
        val pool = Executors.newFixedThreadPool(8)
        try {
            val futures = (1..32).map {
                pool.submit(Callable { OneCroreWidgetProvider.widgetActionToken(context) })
            }
            val tokens = futures.map { it.get() }.toSet()
            assertEquals(1, tokens.size)
            assertTrue(tokens.single().isNotBlank())
        } finally {
            pool.shutdownNow()
        }
    }
}
