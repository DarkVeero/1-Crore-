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
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.notifications.ReminderScheduler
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
import java.time.LocalDate

// Round 7 Area A (counter/history/settings) regression tests.
@RunWith(RobolectricTestRunner::class)
class AreaARound7Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        if (FirebaseApp.getApps(context).isEmpty()) {
            FirebaseApp.initializeApp(context)
        }
        WidgetAndFloatingBridge.resetForTest(context)
        GroupRepository.resetForTest(context)
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        WidgetAndFloatingBridge.resetForTest(context)
        GroupRepository.resetForTest(context)
        db.close()
    }

    private fun repo() = DuroodRepository(
        localDb = db,
        firestore = FirebaseFirestore.getInstance(),
        auth = FirebaseAuth.getInstance(),
        appContext = context
    )

    // P0: CustomCounterEntity carries metadataPendingSync
    // (migration + DAO already referenced it).
    @Test
    fun customCounterMetadataFieldExists() = runBlocking {
        val counter = CustomCounterEntity(
            id = "c1", userId = "u", name = "Zikr", targetCount = 100L,
            metadataPendingSync = true
        )
        assertTrue(counter.metadataPendingSync)
        db.customCounterDao().upsertCounter(counter)
        assertTrue(db.customCounterDao().getCounter("c1")!!.metadataPendingSync)
    }

    // P1: deletion guard covers floating start, GroupManager
    // mutations and reminder arming; total budget < expiry.
    @Test
    fun deletionGuardCoversFloatingGroupsReminders() = runBlocking {
        val userId = "r7a_delete_user"
        WidgetAndFloatingBridge.setActiveUserId(context, userId)
        WidgetAndFloatingBridge.beginAccountDeletion(context, userId)

        assertFalse(FloatingCounterManager.startFloatingButton(context))
        assertFalse(FloatingCounterManager.requestEnableFloatingButton(context))

        val create = GroupRepository.createGroup(
            context = context, creatorUserId = userId,
            creatorDisplayName = "A", name = "G",
            type = GroupType.MAIN_DUROOD
        )
        assertTrue("group create must refuse during deletion", create.isFailure)

        val adjust = GroupRepository.adjustMainGroupCount(
            context = context, userId = userId, displayName = "A",
            groupId = "g1", delta = 1L
        )
        assertTrue("group adjust must refuse during deletion", adjust.isFailure)

        ReminderScheduler.resetForTest(context)
        ReminderScheduler.scheduleReminders(
            context = context, enabled = true,
            r1Hour = 18, r1Minute = 0, r2Hour = 21, r2Minute = 0,
            userId = userId
        )
        assertNull(
            "reminder arming must refuse during deletion",
            ReminderScheduler.getSavedScheduleConfig(context)
        )

        assertTrue(
            WidgetAndFloatingBridge.DELETE_TOTAL_BUDGET_MILLIS <
                WidgetAndFloatingBridge.DELETION_GUARD_EXPIRY_MILLIS
        )
        // Phase budget never exceeds cap or deadline.
        assertEquals(
            5_000L,
            DuroodRepository.deletePhaseBudgetMillis(
                deadlineMillis = 10_000L, phaseCapMillis = 20_000L,
                nowMillis = 5_000L
            )
        )
        assertEquals(
            0L,
            DuroodRepository.deletePhaseBudgetMillis(
                deadlineMillis = 10_000L, phaseCapMillis = 20_000L,
                nowMillis = 11_000L
            )
        )
    }

    // P2: tap-pending day adopts the cloud target; a
    // metadata-pending day keeps its local target.
    @Test
    fun dayTargetAdoption() {
        val today = LocalDate.now().toString()
        val tapPending = DailyCountEntity(
            userId = "u", dateKey = today, count = 100L,
            pendingSync = true, updatedAtMillis = 500L,
            dailyTarget = 2600, lastSyncedCount = 100L,
            metadataPendingSync = false
        )
        val adopted = DuroodRepository.resolveDailyCountConflict(
            uid = "u", dateKey = today, todayDateKey = today,
            local = tapPending, cloudCount = 100L,
            cloudUpdatedAtMillis = 400L, cloudDailyTarget = 3100
        )
        assertEquals(3100, adopted.dailyTarget)
        assertFalse(adopted.metadataPendingSync)

        val metaPending = tapPending.copy(metadataPendingSync = true)
        val kept = DuroodRepository.resolveDailyCountConflict(
            uid = "u", dateKey = today, todayDateKey = today,
            local = metaPending, cloudCount = 100L,
            cloudUpdatedAtMillis = 400L, cloudDailyTarget = 3100
        )
        assertEquals(2600, kept.dailyTarget)
        assertTrue(kept.metadataPendingSync)
    }

    // P2: profile stamps are never fabricated — legacy cloud
    // field beats an older local stamp; merged stamp is the
    // winner's, not max(both).
    @Test
    fun profileStampRules() {
        // Unstamped legacy cloud doc newer than local stamp.
        assertFalse(
            DuroodRepository.profileFieldLocalWins(
                localPending = true, localStamp = 1_000L,
                cloudStamp = null, cloudUpdatedMillis = 2_000L
            )
        )
        assertTrue(
            DuroodRepository.profileFieldLocalWins(
                localPending = true, localStamp = 3_000L,
                cloudStamp = null, cloudUpdatedMillis = 2_000L
            )
        )
        assertFalse(
            DuroodRepository.profileFieldLocalWins(
                localPending = true, localStamp = 0L,
                cloudStamp = null, cloudUpdatedMillis = 0L
            )
        )
        assertEquals(
            2_000L,
            DuroodRepository.mergedProfileStamp(
                localWins = false, valuesEqual = false,
                localStamp = 9_000L, cloudStamp = 2_000L
            )
        )
        assertEquals(
            9_000L,
            DuroodRepository.mergedProfileStamp(
                localWins = true, valuesEqual = false,
                localStamp = 9_000L, cloudStamp = 2_000L
            )
        )
    }

    // P2: stale backup keeps local day target, fresh counter
    // is metadata-pending, equal profile fields do not warn.
    @Test
    fun staleBackupDayTargetFreshCounterAndEqualProfile() = runBlocking {
        val userId = "r7a_stale_user"
        val repository = repo()
        val now = System.currentTimeMillis()
        val today = LocalDate.now().toString()
        db.userProfileDao().upsertProfile(
            UserProfileEntity(
                userId = userId, displayName = "Same", dailyTarget = 3100,
                setupCompleted = true, pendingSync = false,
                updatedAtMillis = now,
                displayNameUpdatedAtMillis = now,
                dailyTargetUpdatedAtMillis = now
            )
        )
        db.dailyCountDao().upsertDay(
            DailyCountEntity(
                userId = userId, dateKey = today, count = 500L,
                pendingSync = false, updatedAtMillis = now,
                dailyTarget = 3100, lastSyncedCount = 500L
            )
        )
        val exportedAt = now - 86_400_000L
        val backup = """
            {"app":"1 Crore","version":2,"exportedAtMillis":$exportedAt,
             "profile":{"displayName":"Same","dailyTarget":3100,
               "displayNameUpdatedAtMillis":$exportedAt,
               "dailyTargetUpdatedAtMillis":$exportedAt},
             "dailyCounts":[{"dateKey":"$today","count":500,
               "dailyTarget":2600,
               "updatedAtMillis":$exportedAt,"lastSyncedCount":500}],
             "customCounters":[{"id":"fresh1","name":"Fresh",
               "targetCount":1000,"currentCount":10,
               "updatedAtMillis":$exportedAt,"lastSyncedCount":10}]}
        """.trimIndent()
        val outcome = repository.restoreBackupJson(userId, backup).getOrThrow()
        assertEquals(
            "stale backup day target must not re-judge the day",
            3100, db.dailyCountDao().getDay(userId, today)!!.dailyTarget
        )
        val fresh = db.customCounterDao().getCounter("fresh1")!!
        assertTrue(
            "fresh restored counter must be metadata-pending",
            fresh.metadataPendingSync
        )
        assertNotNull("kept-back day target must warn", outcome.warning)
    }

    // P3: codec duplicates collapse whole-entry; profile
    // (incl. theme) round-trips; trimmed name length exports.
    @Test
    fun codecDuplicatesProfileRoundTripTrimmedName() {
        val now = System.currentTimeMillis()
        val json = """
            {"app":"1 Crore","version":2,"exportedAtMillis":$now,
             "profile":{"displayName":"  A  ","dailyTarget":3100,
               "reminder1Hour":6,"reminder1Minute":30,
               "reminder2Hour":20,"reminder2Minute":15,
               "remindersEnabled":false,"themeMode":"red"},
             "dailyCounts":[
               {"dateKey":"2026-12-01","count":900,"dailyTarget":2600,
                "updatedAtMillis":${now - 2000},"lastSyncedCount":900},
               {"dateKey":"2026-12-01","count":300,"dailyTarget":3100,
                "updatedAtMillis":${now - 1000},"lastSyncedCount":300}],
             "customCounters":[
               {"id":"c1","name":"Old","targetCount":100,
                "currentCount":50,"updatedAtMillis":${now - 2000}},
               {"id":"c1","name":"New","targetCount":200,
                "currentCount":50,"updatedAtMillis":${now - 1000}}]}
        """.trimIndent()
        val payload = BackupCodec.verifyBackupRoundTrip(json).getOrThrow()
        // Newer whole day entry wins (count+target+baseline).
        assertEquals(listOf("2026-12-01" to 300L), payload.days)
        assertEquals(3100, payload.dayDailyTargets["2026-12-01"])
        assertEquals(300L, payload.dayLastSyncedCounts["2026-12-01"])
        // Equal-count newer counter rename wins.
        assertEquals("New", payload.customCounters.single().name)
        assertEquals(200L, payload.customCounters.single().targetCount)
        assertEquals("bw", payload.themeMode)
        assertEquals("A", payload.displayName)

        // Name length judged trimmed on export.
        val profile = UserProfileEntity(
            userId = "u",
            displayName = "  " + "x".repeat(79) + "  ",
            dailyTarget = 2600, setupCompleted = true
        )
        val encoded = BackupCodec.encode(profile, emptyList(), emptyList())
        val decoded = BackupCodec.verifyBackupRoundTrip(encoded).getOrThrow()
        assertEquals("x".repeat(79), decoded.displayName)
    }
}
