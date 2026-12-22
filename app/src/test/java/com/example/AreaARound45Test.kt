package com.example

import android.content.Context
import android.content.SharedPreferences
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.BackupCodec
import com.example.data.DuroodRepository
import com.example.data.local.AppDatabase
import com.example.data.local.CustomCounterEntity
import com.example.data.local.DailyCountEntity
import com.example.data.local.UserProfileEntity
import com.example.data.local.cleanCounterNameInput
import com.example.data.local.counterRowNeedsHeal
import com.example.data.local.dayRowNeedsHeal
import com.example.data.local.healedCounterForPush
import com.example.data.local.healedDayForPush
import com.example.data.local.healedProfileForPush
import com.example.data.local.nameNeedsHeal
import com.example.data.local.stampNeedsHeal
import com.example.data.remote.FirestoreDailyCount
import com.example.ui.exactCapRefusal
import com.example.widget.WidgetAndFloatingBridge
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.LocalDate

// Round 45 Area A regression tests (written, not
// run here — Gradle blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaARound45Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var prefs: SharedPreferences

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WidgetAndFloatingBridge.resetForTest(context)
        prefs = context.getSharedPreferences(
            "round45_prefs", Context.MODE_PRIVATE
        )
        prefs.edit().clear().commit()
        db = Room.inMemoryDatabaseBuilder(
            context, AppDatabase::class.java
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        WidgetAndFloatingBridge.resetForTest(context)
        db.close()
    }

    // F1: pre-push heal clamps every rules-refused
    // day/counter/profile field; legit rows return
    // byte-identically; healed rows export.
    @Test
    fun prePushHealClampsCorruptLegitUnchanged() {
        val now = System.currentTimeMillis()
        val today = LocalDate.now().toString()

        val corruptDay = DailyCountEntity(
            userId = "u", dateKey = today,
            count = Long.MAX_VALUE, pendingSync = true,
            updatedAtMillis = -5L, dailyTarget = 20_000_000,
            lastSyncedCount = Long.MAX_VALUE
        )
        val healedDay = healedDayForPush(corruptDay, now)
        assertEquals(100_000_000L, healedDay.count)
        assertEquals(10_000_000, healedDay.dailyTarget)
        assertEquals(100_000_000L, healedDay.lastSyncedCount)
        assertTrue(healedDay.updatedAtMillis in
            now - 5_000L..now + 5_000L)
        assertTrue(healedDay.pendingSync)
        BackupCodec.encode(null, listOf(healedDay))

        // Negative target reads unrecorded (0).
        assertEquals(
            0,
            healedDayForPush(
                corruptDay.copy(
                    count = 5L, dailyTarget = -3,
                    updatedAtMillis = now,
                    lastSyncedCount = 5L
                ), now
            ).dailyTarget
        )
        val legitDay = corruptDay.copy(
            count = 42L, updatedAtMillis = now,
            dailyTarget = 2600, lastSyncedCount = 40L
        )
        assertEquals(legitDay, healedDayForPush(legitDay, now))

        val corruptCounter = CustomCounterEntity(
            id = "c1", userId = "u", name = "   ",
            targetCount = Long.MAX_VALUE,
            currentCount = Long.MAX_VALUE,
            pendingSync = true, updatedAtMillis = -1L,
            lastSyncedCount = Long.MAX_VALUE
        )
        val healedCounter =
            healedCounterForPush(corruptCounter, now)
        assertEquals("Counter", healedCounter.name)
        assertEquals(100_000_000L, healedCounter.targetCount)
        assertEquals(100_000_000L, healedCounter.currentCount)
        assertEquals(
            100_000_000L, healedCounter.lastSyncedCount
        )
        assertTrue(healedCounter.metadataPendingSync)
        BackupCodec.encode(null, emptyList(), listOf(healedCounter))

        // Mega name heals bounded to 80.
        val mega = healedCounterForPush(
            corruptCounter.copy(
                name = "x".repeat(5_000),
                targetCount = 10L, currentCount = 5L,
                updatedAtMillis = now, lastSyncedCount = 5L
            ), now
        )
        assertEquals(80, mega.name.length)

        val legitCounter = corruptCounter.copy(
            name = "Zikr", targetCount = 1000L,
            currentCount = 42L, updatedAtMillis = now,
            lastSyncedCount = 40L
        )
        assertEquals(
            legitCounter, healedCounterForPush(legitCounter, now)
        )

        val corruptProfile = UserProfileEntity(
            userId = "u", displayName = "",
            dailyTarget = 99_000_000, setupCompleted = true,
            reminder1Hour = 99, reminder1Minute = 99,
            reminder2Hour = -1, reminder2Minute = 61,
            startedAtMillis = -7L,
            lastSyncedAtMillis = 123_456L,
            pendingSync = true, updatedAtMillis = Long.MAX_VALUE,
            displayNameUpdatedAtMillis = -1L,
            remindersUpdatedAtMillis = Long.MAX_VALUE
        )
        val healedProfile =
            healedProfileForPush(corruptProfile, now)
        assertEquals("Friend", healedProfile.displayName)
        assertEquals(10_000_000, healedProfile.dailyTarget)
        assertEquals(23, healedProfile.reminder1Hour)
        assertEquals(59, healedProfile.reminder1Minute)
        assertEquals(0, healedProfile.reminder2Hour)
        assertEquals(59, healedProfile.reminder2Minute)
        assertEquals(0L, healedProfile.startedAtMillis)
        assertEquals(0L, healedProfile.displayNameUpdatedAtMillis)
        // Pending + lastSynced proof preserved.
        assertTrue(healedProfile.pendingSync)
        assertEquals(123_456L, healedProfile.lastSyncedAtMillis)
        BackupCodec.encode(healedProfile, emptyList())

        val legitProfile = corruptProfile.copy(
            displayName = "Amina", dailyTarget = 2600,
            reminder1Hour = 18, reminder1Minute = 0,
            reminder2Hour = 21, reminder2Minute = 0,
            startedAtMillis = now - 86_400_000L,
            updatedAtMillis = now,
            displayNameUpdatedAtMillis = now,
            remindersUpdatedAtMillis = 0L
        )
        assertEquals(
            legitProfile, healedProfileForPush(legitProfile, now)
        )

        // Payload stamp judge + isolation judge.
        assertEquals(now, DuroodRepository.pushClientStamp(now, now))
        assertEquals(0L, DuroodRepository.pushClientStamp(0L, now))
        assertTrue(
            DuroodRepository.pushClientStamp(-5L, now) >=
                now - 5_000L
        )
        assertTrue(
            DuroodRepository.isolatablePushFailure(
                "PERMISSION_DENIED"
            )
        )
        assertTrue(
            DuroodRepository.isolatablePushFailure(
                "INVALID_ARGUMENT"
            )
        )
        assertFalse(
            DuroodRepository.isolatablePushFailure("UNAVAILABLE")
        )
        assertFalse(
            DuroodRepository.isolatablePushFailure(null)
        )

        // Healed cloud day fields omit an unrecorded
        // target instead of writing rules-refused 0.
        val fields = DuroodRepository.healedDayFields(
            "u",
            FirestoreDailyCount(
                id = today, userId = "u", dateKey = today,
                count = 5L, dailyTarget = 99_000_000
            ),
            nowMillis = now
        )
        assertNull(fields["dailyTarget"])
    }

    // F2/F3: at-cap rows with corrupt baseline /
    // stamp / name need heal, reach the DAO, and
    // zero-move writes the heal; legit cap writes
    // nothing.
    @Test
    fun atCapCorruptFieldsHealOnTap() = runBlocking {
        val now = System.currentTimeMillis()
        val today = LocalDate.now().toString()
        val max = 100_000_000L

        val corruptBaseline = DailyCountEntity(
            userId = "u", dateKey = today, count = max,
            pendingSync = false, updatedAtMillis = now,
            dailyTarget = 2600,
            lastSyncedCount = Long.MAX_VALUE
        )
        assertTrue(dayRowNeedsHeal(corruptBaseline, now))
        assertFalse(exactCapRefusal(max, true, true, max))
        assertTrue(exactCapRefusal(max, true, false, max))

        // Stamp-only corruption heals at zero move.
        db.dailyCountDao().upsertDay(
            corruptBaseline.copy(
                lastSyncedCount = max,
                updatedAtMillis = Long.MAX_VALUE
            )
        )
        var result = db.dailyCountDao().incrementDayResult(
            "u", today, 1L, now, target = 2600
        )
        assertEquals(0L, result.added)
        assertTrue(result.wrotePending)
        var day = db.dailyCountDao().getDay("u", today)!!
        assertTrue(day.updatedAtMillis in
            now - 5_000L..now + 5_000L)
        BackupCodec.encode(null, listOf(day))

        // Legit cap: no write at all.
        val legit = day.copy(
            pendingSync = false, updatedAtMillis = now
        )
        db.dailyCountDao().upsertDay(legit)
        result = db.dailyCountDao().incrementDayResult(
            "u", today, 1L, now, target = 2600
        )
        assertEquals(0L, result.added)
        assertFalse(result.wrotePending)
        assertEquals(legit, db.dailyCountDao().getDay("u", today))

        // Counter blank name + negative stamp at cap.
        val counter = CustomCounterEntity(
            id = "c1", userId = "u", name = "",
            targetCount = 1000L, currentCount = max,
            pendingSync = false, updatedAtMillis = -9L,
            lastSyncedCount = max
        )
        assertTrue(counterRowNeedsHeal(counter, now))
        db.customCounterDao().upsertCounter(counter)
        val counterResult = db.customCounterDao()
            .incrementCounterResult("u", "c1", 1L, now)
        assertEquals(0L, counterResult.added)
        assertTrue(counterResult.wrotePending)
        val healed = db.customCounterDao().getCounter("c1")!!
        assertEquals("Counter", healed.name)
        assertTrue(healed.metadataPendingSync)
        assertTrue(healed.pendingSync)
        BackupCodec.encode(null, emptyList(), listOf(healed))

        // Mega name heals on zero-delta adjust;
        // rename save with blank input + blank
        // existing no longer keeps the blank.
        db.customCounterDao().upsertCounter(
            healed.copy(
                name = "y".repeat(3_000), currentCount = 42L,
                pendingSync = false, updatedAtMillis = now
            )
        )
        db.customCounterDao().adjustCounter("u", "c1", 0L, now)
        assertEquals(
            80, db.customCounterDao().getCounter("c1")!!.name.length
        )
        assertEquals(
            "Counter", cleanCounterNameInput("  ", "")
        )
        assertEquals(
            80, cleanCounterNameInput("z".repeat(500), "Old").length
        )

        // Stamp/name judges.
        assertFalse(stampNeedsHeal(0L, now))
        assertFalse(stampNeedsHeal(now, now))
        assertTrue(stampNeedsHeal(111L, now))
        assertTrue(stampNeedsHeal(Long.MAX_VALUE, now))
        assertFalse(nameNeedsHeal(" Zikr "))
        assertTrue(nameNeedsHeal("   "))
        assertTrue(nameNeedsHeal(" ".repeat(90) + "Zikr"))
    }

    // F4: negative epoch seeds like the top end,
    // never colliding with a small snapshot epoch.
    @Test
    fun negativeEpochSeedsWallClock() {
        val seed = 1_700_000_000_000L
        assertEquals(
            seed,
            WidgetAndFloatingBridge.nextUnsyncedTapEpoch(-9L, seed)
        )
        assertEquals(
            seed,
            WidgetAndFloatingBridge
                .nextUnsyncedTapEpoch(Long.MAX_VALUE, seed)
        )
        // Seed floor: even a corrupt small seed
        // cannot land on epoch 1.
        assertTrue(
            WidgetAndFloatingBridge
                .nextUnsyncedTapEpoch(-1L, 5L) > 1_000_000L
        )
        assertEquals(
            2L, WidgetAndFloatingBridge.nextUnsyncedTapEpoch(1L)
        )
        assertEquals(
            1L, WidgetAndFloatingBridge.nextUnsyncedTapEpoch(0L)
        )
    }

    // F5: a preserved set stored as small chunks
    // re-marks with the ACTUAL part count (v2) and
    // stays readable; a bricked arithmetic marker
    // migrates instead of refusing forever; a
    // genuinely partial full-chunk set still
    // refuses whole.
    @Test
    fun smallChunkSetMarkerActualParts() {
        prefs.edit()
            .putString("k#corrupt_raw", "abc")
            .putString("k#corrupt_raw#2", "def")
            .commit()
        assertEquals("abcdef", prefs.readPreservedCorruptRaw("k"))
        prefs.preserveCorruptRaw("k", "abcdef")
        val marker = prefs.getString("k#corrupt_raw#marker", null)!!
        assertTrue(marker.startsWith("v2:2"))
        assertEquals("abcdef", prefs.readPreservedCorruptRaw("k"))

        // Bricked pre-45 marker: count 1, parts 2.
        prefs.edit()
            .putString("b#corrupt_raw", "abc")
            .putString("b#corrupt_raw#2", "def")
            .putString("b#corrupt_raw#marker", "1\n999:stale")
            .commit()
        assertEquals("abcdef", prefs.readPreservedCorruptRaw("b"))
        prefs.preserveCorruptRaw("b", "abcdef")
        assertTrue(
            prefs.getString("b#corrupt_raw#marker", null)!!
                .startsWith("v2:2")
        )
        assertEquals("abcdef", prefs.readPreservedCorruptRaw("b"))

        // Genuine partial: one full chunk, marker
        // says 2 — missing tail refuses whole.
        prefs.edit()
            .putString(
                "p#corrupt_raw",
                "x".repeat(CORRUPT_RAW_CHUNK_CHARS)
            )
            .putString("p#corrupt_raw#marker", "v2:2")
            .commit()
        assertNull(prefs.readPreservedCorruptRaw("p"))
    }

    // F6: a pre-45 (unversioned) marker fingerprint
    // is not trusted — an evicted entry re-preserves
    // instead of short-circuiting, and the
    // alreadyPreserved re-mark drops stale
    // fingerprints instead of carrying them.
    @Test
    fun stalePre45FingerprintMigrates() {
        prefs.preserveCorruptRaw("s", "entry-a")
        val v2Marker =
            prefs.getString("s#corrupt_raw#marker", null)!!
        assertTrue(v2Marker.startsWith("v2:"))
        val fingerprintA = v2Marker.split("\n")[1]

        // Simulate pre-45 state: entry-a evicted,
        // only entry-b preserved, plain marker still
        // carrying entry-a's fingerprint.
        prefs.edit()
            .putString("s#corrupt_raw", "entry-b")
            .remove("s#corrupt_raw#2")
            .putString(
                "s#corrupt_raw#marker", "1\n$fingerprintA"
            )
            .commit()
        prefs.preserveCorruptRaw("s", "entry-a")
        val read = prefs.readPreservedCorruptRaw("s")!!
        assertTrue(read.contains("entry-a"))
        assertTrue(read.contains("entry-b"))
        assertTrue(
            prefs.getString("s#corrupt_raw#marker", null)!!
                .startsWith("v2:")
        )

        // alreadyPreserved path: stale fingerprint in
        // a plain marker is dropped on re-mark.
        prefs.edit()
            .putString("t#corrupt_raw", "entry-a")
            .putString(
                "t#corrupt_raw#marker", "1\n999:deadbeefstale"
            )
            .commit()
        prefs.preserveCorruptRaw("t", "entry-a")
        val marker =
            prefs.getString("t#corrupt_raw#marker", null)!!
        assertTrue(marker.startsWith("v2:1"))
        assertFalse(marker.contains("deadbeefstale"))
        assertEquals("entry-a", prefs.readPreservedCorruptRaw("t"))
    }
}
