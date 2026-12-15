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
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.LocalDate

// Round 6 Area A (counter/history/settings) regression tests.
@RunWith(RobolectricTestRunner::class)
class AreaARound6Test {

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

    // P1: the persisted deletion guard blocks widget taps and
    // repository mutations, and expires if the process died
    // mid-delete.
    @Test
    fun deletionGuardBlocksWidgetAndRepoMutations() = runBlocking {
        val userId = "r6a_delete_user"
        val repository = repo()
        WidgetAndFloatingBridge.setActiveUserId(context, userId)
        WidgetAndFloatingBridge.beginAccountDeletion(context, userId)
        assertTrue(WidgetAndFloatingBridge.isDeletionInProgress(context, userId))
        assertFalse(WidgetAndFloatingBridge.hasRealUserId(context))

        val snap = WidgetAndFloatingBridge.incrementCountAndSync(
            context, db = db, userIdOverride = userId
        )
        assertFalse("widget tap must refuse during deletion", snap.accepted)
        assertNull(db.dailyCountDao().getDay(userId, LocalDate.now().toString()))

        try {
            repository.incrementCount(userId, LocalDate.now().toString(), 1L)
            fail("repository mutation must refuse during deletion")
        } catch (expected: IllegalStateException) {
            // expected
        }

        // Expiry: a guard older than the expiry clears itself.
        val future = System.currentTimeMillis() +
            WidgetAndFloatingBridge.DELETION_GUARD_EXPIRY_MILLIS + 1L
        assertNull(WidgetAndFloatingBridge.deletingUserId(context, future))
        assertFalse(WidgetAndFloatingBridge.isDeletionInProgress(context, userId))
    }

    // P2: count-pending and metadata-pending are distinct. A
    // tap-pending day/counter does not block cloud metadata; a
    // metadata-pending one still uploads.
    @Test
    fun metadataPendingDistinguishedFromCountPending() = runBlocking {
        val today = LocalDate.now().toString()
        val tapPending = DailyCountEntity(
            userId = "u", dateKey = today, count = 100L,
            pendingSync = true, updatedAtMillis = 500L,
            dailyTarget = 2600, lastSyncedCount = 100L,
            metadataPendingSync = false
        )
        val resolved = DuroodRepository.resolveDailyCountConflict(
            uid = "u", dateKey = today, todayDateKey = today,
            local = tapPending, cloudCount = 100L,
            cloudUpdatedAtMillis = 400L, cloudDailyTarget = 3100
        )
        assertFalse(
            "tap-only pending must not keep stale target pending",
            resolved.pendingSync
        )
        assertFalse(resolved.metadataPendingSync)

        val metaPending = tapPending.copy(metadataPendingSync = true)
        val resolvedMeta = DuroodRepository.resolveDailyCountConflict(
            uid = "u", dateKey = today, todayDateKey = today,
            local = metaPending, cloudCount = 100L,
            cloudUpdatedAtMillis = 400L, cloudDailyTarget = 3100
        )
        assertTrue(resolvedMeta.pendingSync)
        assertTrue(resolvedMeta.metadataPendingSync)

        // Counter metadata merge: tap-pending lets cloud rename win.
        assertTrue(
            DuroodRepository.preferCloudCounterMetadata(
                localMetadataPending = false,
                cloudUpdatedMillis = 9_999L, lastSyncedAtMillis = 100L
            )
        )
        assertFalse(
            DuroodRepository.preferCloudCounterMetadata(
                localMetadataPending = true,
                cloudUpdatedMillis = 9_999L, lastSyncedAtMillis = 100L
            )
        )

        // DAO: a tap does not set the metadata flag; a rename does;
        // mark-synced clears it.
        val userId = "r6a_meta_user"
        db.customCounterDao().upsertCounter(
            CustomCounterEntity(
                id = "c1", userId = userId, name = "Old",
                targetCount = 100L, currentCount = 10L,
                pendingSync = false, updatedAtMillis = 500L,
                lastSyncedCount = 10L
            )
        )
        db.customCounterDao().incrementCounter(userId, "c1", 1L, 600L)
        var counter = db.customCounterDao().getCounter("c1")!!
        assertTrue(counter.pendingSync)
        assertFalse(counter.metadataPendingSync)
        db.customCounterDao().updateCounterMeta(userId, "c1", "New", 100L, 700L)
        counter = db.customCounterDao().getCounter("c1")!!
        assertTrue(counter.metadataPendingSync)
        db.customCounterDao().markCounterSyncedWithBaseline("c1", 11L)
        counter = db.customCounterDao().getCounter("c1")!!
        assertFalse(counter.pendingSync)
        assertFalse(counter.metadataPendingSync)
    }

    // P2: profile field edits stamp only their own field.
    @Test
    fun profileFieldStampsArePerField() = runBlocking {
        val userId = "r6a_stamp_user"
        val repository = repo()
        db.userProfileDao().upsertProfile(
            UserProfileEntity(
                userId = userId, displayName = "A", dailyTarget = 2600,
                setupCompleted = true, pendingSync = false,
                updatedAtMillis = 500L,
                displayNameUpdatedAtMillis = 111L,
                dailyTargetUpdatedAtMillis = 222L,
                remindersUpdatedAtMillis = 333L
            )
        )
        repository.updatePlan(userId, 3100)
        val profile = db.userProfileDao().getProfile(userId)!!
        assertTrue(profile.dailyTargetUpdatedAtMillis > 222L)
        assertEquals(111L, profile.displayNameUpdatedAtMillis)
        assertEquals(333L, profile.remindersUpdatedAtMillis)
    }

    // P2: a stale backup keeps the newer local profile and the
    // newer manual reduction, and says so in the warning.
    @Test
    fun staleBackupKeepsNewerProfileAndReduction() = runBlocking {
        val userId = "r6a_stale_user"
        val repository = repo()
        val now = System.currentTimeMillis()
        val today = LocalDate.now().toString()
        db.userProfileDao().upsertProfile(
            UserProfileEntity(
                userId = userId, displayName = "New Name", dailyTarget = 3100,
                setupCompleted = true, pendingSync = false,
                updatedAtMillis = now,
                displayNameUpdatedAtMillis = now,
                dailyTargetUpdatedAtMillis = now,
                remindersUpdatedAtMillis = now
            )
        )
        db.dailyCountDao().upsertDay(
            DailyCountEntity(
                userId = userId, dateKey = today, count = 300L,
                pendingSync = true, isManualEdit = true,
                updatedAtMillis = now, dailyTarget = 3100,
                lastSyncedCount = 900L
            )
        )
        val exportedAt = now - 86_400_000L
        val backup = """
            {"app":"1 Crore","version":2,"exportedAtMillis":$exportedAt,
             "profile":{"displayName":"Old Name","dailyTarget":2600,
               "displayNameUpdatedAtMillis":$exportedAt,
               "dailyTargetUpdatedAtMillis":$exportedAt},
             "dailyCounts":[{"dateKey":"$today","count":900,
               "updatedAtMillis":$exportedAt,"lastSyncedCount":900}]}
        """.trimIndent()
        val outcome = repository.restoreBackupJson(userId, backup).getOrThrow()
        val profile = db.userProfileDao().getProfile(userId)!!
        assertEquals("New Name", profile.displayName)
        assertEquals(3100, profile.dailyTarget)
        assertEquals(300L, db.dailyCountDao().getDay(userId, today)!!.count)
        assertNotNull("stale restore must warn", outcome.warning)
    }

    // P3: deleting a counter clears its conflict block + queue.
    @Test
    fun counterConflictClearedOnDelete() = runBlocking {
        val userId = "r6a_conflict_user"
        val repository = repo()
        val counter = CustomCounterEntity(
            id = "c1", userId = userId, name = "Zikr", targetCount = 1000L,
            currentCount = 600L, pendingSync = true, isManualEdit = true,
            updatedAtMillis = 500L, lastSyncedCount = 500L
        )
        db.customCounterDao().upsertCounter(counter)
        assertTrue(repository.isManualCounterConflicted(userId, counter, 550L))
        assertEquals(1, repository.peekNewManualEditConflicts().size)
        repository.deleteCustomCounter(userId, "c1")
        assertTrue(repository.peekNewManualEditConflicts().isEmpty())
        // No prefs block survives: a fresh check re-derives from
        // the baseline instead of the stale block.
        val prefs = context.getSharedPreferences(
            "one_crore_manual_edit_conflicts", Context.MODE_PRIVATE
        )
        assertFalse(prefs.contains("$userId|counter:c1"))
    }

    // P3: inside a transaction the stale-block clear is deferred
    // (collectStaleClears) — no prefs/queue side effect until the
    // caller clears after commit.
    @Test
    fun txStaleClearDeferred() = runBlocking {
        val userId = "r6a_tx_user"
        val repository = repo()
        val today = LocalDate.now().toString()
        val day = DailyCountEntity(
            userId = userId, dateKey = today, count = 300L,
            pendingSync = true, isManualEdit = true,
            updatedAtMillis = 500L, lastSyncedCount = 200L
        )
        db.dailyCountDao().upsertDay(day)
        assertTrue(repository.isManualEditConflicted(userId, day, 500L))
        assertEquals(1, repository.peekNewManualEditConflicts().size)

        val clears = mutableListOf<String>()
        assertFalse(
            repository.isManualEditConflicted(
                userId, day, 300L, record = false, collectStaleClears = clears
            )
        )
        assertEquals(listOf(today), clears)
        // Still blocked/queued until the post-commit clear.
        assertEquals(1, repository.peekNewManualEditConflicts().size)
    }

    // P2: backup carries profile field stamps through the
    // round-trip gate.
    @Test
    fun backupProfileStampsRoundTrip() {
        val stamp = System.currentTimeMillis() - 60_000L
        val profile = UserProfileEntity(
            userId = "u", displayName = "A", dailyTarget = 2600,
            setupCompleted = true,
            displayNameUpdatedAtMillis = stamp,
            dailyTargetUpdatedAtMillis = stamp + 1L,
            remindersUpdatedAtMillis = stamp + 2L,
            themeUpdatedAtMillis = stamp + 3L
        )
        val encoded = BackupCodec.encode(profile, emptyList(), emptyList())
        val payload = BackupCodec.verifyBackupRoundTrip(encoded).getOrThrow()
        assertEquals(stamp, payload.displayNameUpdatedAtMillis)
        assertEquals(stamp + 1L, payload.dailyTargetUpdatedAtMillis)
        assertEquals(stamp + 2L, payload.remindersUpdatedAtMillis)
        assertEquals(stamp + 3L, payload.themeUpdatedAtMillis)
    }
}
