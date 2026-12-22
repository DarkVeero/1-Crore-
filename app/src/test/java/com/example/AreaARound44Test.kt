package com.example

import android.content.Context
import android.content.SharedPreferences
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.BackupCodec
import com.example.data.local.AppDatabase
import com.example.data.local.CustomCounterEntity
import com.example.data.local.DailyCountEntity
import com.example.data.local.healedDailyTarget
import com.example.data.local.healedSyncBaseline
import com.example.groups.GroupRepository
import com.example.ui.exactCapRefusal
import com.example.ui.persistedTodayForCap
import com.example.ui.shouldEnqueueAfterIncrement
import com.example.widget.OneCroreWidgetProvider
import com.example.widget.WidgetAndFloatingBridge
import kotlinx.coroutines.runBlocking
import com.google.firebase.FirebaseApp
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.LocalDate

// Round 44 Area A regression tests (written, not
// run here — Gradle blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaARound44Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var prefs: SharedPreferences

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WidgetAndFloatingBridge.resetForTest(context)
        prefs = context.getSharedPreferences(
            "round44_prefs", Context.MODE_PRIVATE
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

    // F1: tap heals count AND baseline/target —
    // the healed row exports instead of throwing.
    @Test
    fun tapHealsBaselineAndTargetExportable() = runBlocking {
        val userId = "r44_heal_user"
        val today = LocalDate.now().toString()
        val now = System.currentTimeMillis()
        db.dailyCountDao().upsertDay(
            DailyCountEntity(
                userId = userId, dateKey = today,
                count = Long.MAX_VALUE,
                pendingSync = false, updatedAtMillis = now,
                dailyTarget = 20_000_000,
                lastSyncedCount = Long.MAX_VALUE
            )
        )
        val result = db.dailyCountDao().incrementDayResult(
            userId, today, 1L, now, target = 2600
        )
        assertEquals(0L, result.added)
        assertTrue(result.wrotePending)
        val healed = db.dailyCountDao().getDay(userId, today)!!
        assertEquals(100_000_000L, healed.count)
        assertEquals(100_000_000L, healed.lastSyncedCount)
        assertEquals(10_000_000, healed.dailyTarget)
        assertTrue(healed.pendingSync)
        // Export no longer throws on this row.
        val encoded = BackupCodec.encode(null, listOf(healed))
        assertTrue(encoded.contains("100000000"))
    }

    // F1: over-cap baseline on a small count heals
    // preserving the pending delta honestly — the
    // tap that heals is pending, future taps too,
    // instead of a cemented 100M baseline swallowing
    // every delta. Negative-other-than--1 heals to
    // unknown (-1); legit baseline/target unchanged.
    @Test
    fun baselineHealPreservesPendingDelta() = runBlocking {
        val userId = "r44_delta_user"
        val today = LocalDate.now().toString()
        val now = System.currentTimeMillis()
        db.dailyCountDao().upsertDay(
            DailyCountEntity(
                userId = userId, dateKey = today, count = 5L,
                updatedAtMillis = now, dailyTarget = -3,
                lastSyncedCount = Long.MAX_VALUE
            )
        )
        db.dailyCountDao().incrementDay(
            userId, today, 1L, now, target = 2600
        )
        var row = db.dailyCountDao().getDay(userId, today)!!
        assertEquals(6L, row.count)
        assertEquals(5L, row.lastSyncedCount)
        assertEquals(2600, row.dailyTarget)
        db.dailyCountDao().incrementDay(userId, today, 1L, now)
        row = db.dailyCountDao().getDay(userId, today)!!
        assertEquals(7L, row.count)
        assertEquals(5L, row.lastSyncedCount)

        // Long.MIN baseline = unknown, like display.
        db.dailyCountDao().upsertDay(
            row.copy(
                count = 10L, lastSyncedCount = Long.MIN_VALUE
            )
        )
        db.dailyCountDao().incrementDay(userId, today, 1L, now)
        row = db.dailyCountDao().getDay(userId, today)!!
        assertEquals(-1L, row.lastSyncedCount)

        // Legit baseline/target pass through exactly.
        db.dailyCountDao().upsertDay(
            row.copy(
                count = 5L, dailyTarget = 2600,
                lastSyncedCount = 4L
            )
        )
        db.dailyCountDao().incrementDay(
            userId, today, 1L, now, target = 9999
        )
        row = db.dailyCountDao().getDay(userId, today)!!
        assertEquals(4L, row.lastSyncedCount)
        assertEquals(2600, row.dailyTarget)

        // Pure heal judges.
        assertEquals(-1L, healedSyncBaseline(-1L, 5L, 6L))
        assertEquals(4L, healedSyncBaseline(4L, 5L, 6L))
        assertEquals(
            100_000_000L,
            healedSyncBaseline(
                Long.MAX_VALUE, 100_000_000L, 100_000_000L
            )
        )
        assertEquals(10_000_000, healedDailyTarget(20_000_000, 2600))
        assertEquals(2600, healedDailyTarget(-1, 2600))
        assertEquals(0, healedDailyTarget(0, -5))
        assertEquals(2600, healedDailyTarget(2600, 9999))
    }

    // F1/F3: zero-move legit cap writes nothing and
    // enqueues nothing; zero-move corrupt baseline
    // heals, writes pending, enqueues. Adjust/set
    // twins heal on zero delta / absolute set.
    @Test
    fun zeroMoveHealWritesPendingLegitWritesNothing() =
        runBlocking {
            val userId = "r44_zero_user"
            val today = LocalDate.now().toString()
            val now = System.currentTimeMillis()
            val legit = DailyCountEntity(
                userId = userId, dateKey = today,
                count = 100_000_000L, pendingSync = false,
                // Round 45 F3: legit stamp (111 heals).
                updatedAtMillis = now, dailyTarget = 2600,
                lastSyncedCount = 100_000_000L
            )
            db.dailyCountDao().upsertDay(legit)
            var result = db.dailyCountDao().incrementDayResult(
                userId, today, 1L, now, target = 2600
            )
            assertEquals(0L, result.added)
            assertFalse(result.wrotePending)
            assertFalse(
                shouldEnqueueAfterIncrement(
                    result.added, result.wrotePending
                )
            )
            assertEquals(
                legit, db.dailyCountDao().getDay(userId, today)
            )

            db.dailyCountDao().upsertDay(
                legit.copy(lastSyncedCount = Long.MAX_VALUE)
            )
            result = db.dailyCountDao().incrementDayResult(
                userId, today, 1L, now, target = 2600
            )
            assertEquals(0L, result.added)
            assertTrue(result.wrotePending)
            assertTrue(
                shouldEnqueueAfterIncrement(
                    result.added, result.wrotePending
                )
            )
            assertEquals(
                100_000_000L,
                db.dailyCountDao().getDay(userId, today)!!
                    .lastSyncedCount
            )
            assertTrue(shouldEnqueueAfterIncrement(1L, true))
            assertFalse(shouldEnqueueAfterIncrement(0L, false))
            assertFalse(shouldEnqueueAfterIncrement(-1L, false))

            // adjustDay delta 0 heals baseline/target.
            db.dailyCountDao().upsertDay(
                legit.copy(
                    count = 42L, dailyTarget = Int.MAX_VALUE,
                    lastSyncedCount = Long.MIN_VALUE
                )
            )
            db.dailyCountDao().adjustDay(
                userId, today, 0L, now, target = 2600
            )
            var row = db.dailyCountDao().getDay(userId, today)!!
            assertEquals(42L, row.count)
            assertEquals(10_000_000, row.dailyTarget)
            assertEquals(-1L, row.lastSyncedCount)
            assertTrue(row.pendingSync)

            // setDayCount heals too.
            db.dailyCountDao().upsertDay(
                legit.copy(
                    count = 42L, dailyTarget = -9,
                    lastSyncedCount = Long.MAX_VALUE
                )
            )
            db.dailyCountDao().setDayCount(
                userId, today, 50L, now, target = 2600
            )
            row = db.dailyCountDao().getDay(userId, today)!!
            assertEquals(50L, row.count)
            assertEquals(2600, row.dailyTarget)
            // Pending delta = the set's positive move.
            assertEquals(42L, row.lastSyncedCount)
        }

    // F1/F3 custom twin: tap/adjust/meta/details
    // heal baseline/targetCount; healed counter
    // exports; gone counter writes/enqueues nothing.
    @Test
    fun customHealBaselineAndTarget() = runBlocking {
        val userId = "r44_custom_user"
        val now = System.currentTimeMillis()
        val id = "123e4567-e89b-12d3-a456-426614174000"
        db.customCounterDao().upsertCounter(
            CustomCounterEntity(
                id = id, userId = userId, name = "Zikr",
                targetCount = Long.MAX_VALUE,
                currentCount = Long.MAX_VALUE,
                pendingSync = false, updatedAtMillis = now,
                lastSyncedCount = Long.MAX_VALUE
            )
        )
        var result = db.customCounterDao()
            .incrementCounterResult(userId, id, 1L, now)
        assertEquals(0L, result.added)
        assertTrue(result.wrotePending)
        var counter = db.customCounterDao().getCounter(id)!!
        assertEquals(100_000_000L, counter.currentCount)
        assertEquals(100_000_000L, counter.targetCount)
        assertEquals(100_000_000L, counter.lastSyncedCount)
        val encoded = BackupCodec.encode(
            null, emptyList(), listOf(counter)
        )
        assertTrue(encoded.contains("100000000"))

        // Small count, over-cap baseline: delta honest.
        db.customCounterDao().upsertCounter(
            counter.copy(
                currentCount = 5L, targetCount = 0L,
                lastSyncedCount = Long.MAX_VALUE
            )
        )
        result = db.customCounterDao()
            .incrementCounterResult(userId, id, 1L, now)
        assertEquals(1L, result.added)
        counter = db.customCounterDao().getCounter(id)!!
        assertEquals(6L, counter.currentCount)
        assertEquals(5L, counter.lastSyncedCount)
        assertEquals(1L, counter.targetCount)

        // adjust delta 0 heals; meta heals count too.
        db.customCounterDao().upsertCounter(
            counter.copy(
                currentCount = 42L,
                lastSyncedCount = Long.MIN_VALUE
            )
        )
        db.customCounterDao().adjustCounter(userId, id, 0L, now)
        counter = db.customCounterDao().getCounter(id)!!
        assertEquals(-1L, counter.lastSyncedCount)
        db.customCounterDao().upsertCounter(
            counter.copy(
                currentCount = Long.MAX_VALUE,
                lastSyncedCount = Long.MAX_VALUE
            )
        )
        db.customCounterDao().updateCounterMeta(
            userId, id, "Zikr", 1000L, now
        )
        counter = db.customCounterDao().getCounter(id)!!
        assertEquals(100_000_000L, counter.currentCount)
        assertEquals(100_000_000L, counter.lastSyncedCount)
        assertEquals(1000L, counter.targetCount)

        // Gone counter: -1, nothing written.
        result = db.customCounterDao()
            .incrementCounterResult(userId, "missing", 1L, now)
        assertEquals(-1L, result.added)
        assertFalse(result.wrotePending)
    }

    // F2: an evicted preserved entry re-preserves on
    // re-corruption instead of short-circuiting on
    // its stale marker fingerprint.
    @Test
    fun evictedPreservedEntryRepreserves() {
        val first = "A".repeat(1_500_000)
        val second = "B".repeat(1_500_000)
        prefs.preserveCorruptRaw("evict", first)
        assertEquals(first, prefs.readPreservedCorruptRaw("evict"))
        // Second evicts the first (budget 2M chars).
        prefs.preserveCorruptRaw("evict", second)
        assertEquals(second, prefs.readPreservedCorruptRaw("evict"))
        // Re-corruption of the evicted raw must
        // preserve it again, not short-circuit.
        prefs.preserveCorruptRaw("evict", first)
        assertEquals(first, prefs.readPreservedCorruptRaw("evict"))

        // Mega repr evicting a small entry: same.
        prefs.preserveCorruptRaw("evict2", "old-entry")
        prefs.preserveCorruptRaw(
            "evict2", "M".repeat(2_200_000)
        )
        prefs.preserveCorruptRaw("evict2", "old-entry")
        assertEquals(
            "old-entry", prefs.readPreservedCorruptRaw("evict2")
        )
    }

    // F3 widget twin: zero-added heal returns
    // refused (nothing counted) but the heal wrote
    // pending; legit cap writes nothing.
    @Test
    fun widgetZeroAddedHealWritesPending() = runBlocking {
        FirebaseApp.getApps(context).forEach { it.delete() }
        val userId = "r44_widget_user"
        val today = LocalDate.now()
        WidgetAndFloatingBridge.setActiveUserId(context, userId)
        db.dailyCountDao().upsertDay(
            DailyCountEntity(
                userId = userId, dateKey = today.toString(),
                count = Long.MAX_VALUE, pendingSync = false,
                dailyTarget = 2600,
                lastSyncedCount = Long.MAX_VALUE
            )
        )
        var snap = WidgetAndFloatingBridge.incrementCountAndSync(
            context = context, db = db,
            userIdOverride = userId, todayKey = today.toString()
        )
        assertFalse(snap.accepted)
        assertEquals(100_000_000L, snap.todayCount)
        var row = db.dailyCountDao()
            .getDay(userId, today.toString())!!
        assertEquals(100_000_000L, row.count)
        assertEquals(100_000_000L, row.lastSyncedCount)
        assertTrue(row.pendingSync)

        // Legit cap: refused, row untouched.
        val legitStamp = System.currentTimeMillis()
        db.dailyCountDao().upsertDay(
            row.copy(
                pendingSync = false,
                updatedAtMillis = legitStamp
            )
        )
        snap = WidgetAndFloatingBridge.incrementCountAndSync(
            context = context, db = db,
            userIdOverride = userId, todayKey = today.toString()
        )
        assertFalse(snap.accepted)
        row = db.dailyCountDao().getDay(userId, today.toString())!!
        assertFalse(row.pendingSync)
        assertEquals(legitStamp, row.updatedAtMillis)
    }

    // F4: exact-cap refusal needs the raw row in
    // window; clamped MAX alone (raw absent from
    // recent-366) lets the DAO judge/heal.
    @Test
    fun exactCapRefusalNeedsRawRow() {
        val today = LocalDate.now()
        val max = 100_000_000L
        // Clamped sources at MAX, raw row absent.
        val persistedAbsent = persistedTodayForCap(
            tapDate = today, latestDate = today,
            latestToday = max, uiDate = today,
            uiToday = max, allDaysCountForTapDate = null
        )
        assertEquals(max, persistedAbsent)
        assertFalse(
            exactCapRefusal(persistedAbsent, false, false, max)
        )
        // Raw row present at legit cap: refuse sync.
        assertTrue(exactCapRefusal(max, true, false, max))
        // Round 45 F2: raw at cap but heal-needing
        // reaches the DAO instead of refusing.
        assertFalse(exactCapRefusal(max, true, true, max))
        // Raw over-cap: persisted over MAX, reaches DAO.
        val persistedOver = persistedTodayForCap(
            tapDate = today, latestDate = today,
            latestToday = max, uiDate = today,
            uiToday = max,
            allDaysCountForTapDate = Long.MAX_VALUE
        )
        assertFalse(exactCapRefusal(persistedOver, true, true, max))
        // Under cap never refuses.
        assertFalse(exactCapRefusal(max - 1L, true, false, max))
        assertFalse(exactCapRefusal(0L, false, false, max))
    }

    // F5: escaped base is injective — the old
    // collision pair preserves separately.
    @Test
    fun corruptRawBaseEscapeInjective() {
        assertNotEquals(
            corruptRawBase("x#corrupt_raw"),
            corruptRawBase("x#corrupt_raw#escaped")
        )
        assertNotEquals(
            corruptRawBase("x#corrupt_raw#2"),
            corruptRawBase("x#corrupt_raw")
        )
        assertEquals(
            "plain#corrupt_raw", corruptRawBase("plain")
        )
        prefs.preserveCorruptRaw("x#corrupt_raw", "first-raw")
        prefs.preserveCorruptRaw(
            "x#corrupt_raw#escaped", "second-raw"
        )
        assertEquals(
            "first-raw",
            prefs.readPreservedCorruptRaw("x#corrupt_raw")
        )
        assertEquals(
            "second-raw",
            prefs.readPreservedCorruptRaw(
                "x#corrupt_raw#escaped"
            )
        )
    }

    // F6: total clamps on write, read and render
    // push; legit totals unchanged.
    @Test
    fun widgetTotalClampedWriteReadRender() {
        // Triage C: FirebaseApp left initialized with
        // no user by an earlier class makes the
        // Round 3 identity guard refuse caching.
        FirebaseApp.getApps(context).forEach { it.delete() }
        assertEquals(
            MAX_DISPLAY_TOTAL, boundedDisplayTotal(Long.MAX_VALUE)
        )
        assertEquals(0L, boundedDisplayTotal(Long.MIN_VALUE))
        assertEquals(42L, boundedDisplayTotal(42L))
        assertEquals(
            MAX_DISPLAY_TOTAL, boundedDisplayTotal(MAX_DISPLAY_TOTAL)
        )

        val userId = "r44_total_user"
        WidgetAndFloatingBridge.setActiveUserId(context, userId)
        WidgetAndFloatingBridge.cacheLatestCounts(
            context, Long.MAX_VALUE, Long.MAX_VALUE,
            userId = userId
        )
        assertEquals(
            100_000_000L to MAX_DISPLAY_TOTAL,
            WidgetAndFloatingBridge.getCachedCounts(context)
        )
        // Corrupt the cached total directly: read clamps.
        context.getSharedPreferences(
            "one_crore_widget_floating_prefs", Context.MODE_PRIVATE
        ).edit()
            .putLong("cached_total_count", Long.MAX_VALUE)
            .commit()
        assertEquals(
            MAX_DISPLAY_TOTAL,
            WidgetAndFloatingBridge.getCachedCounts(context).second
        )
        // Render push carries the clamped total.
        OneCroreWidgetProvider.updateAllWidgetsWithCounts(
            context, Long.MAX_VALUE, Long.MAX_VALUE,
            userId = userId
        )
        val pushed =
            OneCroreWidgetProvider.lastPushedWidgetStateForTest()
        assertEquals(100_000_000L, pushed.first)
        assertEquals(MAX_DISPLAY_TOTAL, pushed.second)
    }

    // F7: epoch bump never wraps to a colliding 0;
    // group batch counter saturates to threshold.
    @Test
    fun epochAndBatchOverflowSafe() {
        assertEquals(
            1L, WidgetAndFloatingBridge.nextUnsyncedTapEpoch(0L)
        )
        assertEquals(
            42L, WidgetAndFloatingBridge.nextUnsyncedTapEpoch(41L)
        )
        // Round 45 F4: negative epoch resets to the
        // wall-clock seed, never colliding epoch 1.
        assertEquals(
            1_700_000_000_000L,
            WidgetAndFloatingBridge.nextUnsyncedTapEpoch(
                -9L, 1_700_000_000_000L
            )
        )
        val reset = WidgetAndFloatingBridge
            .nextUnsyncedTapEpoch(Long.MAX_VALUE, 1_700_000_000_000L)
        assertEquals(1_700_000_000_000L, reset)
        assertNotEquals(0L, reset)
        assertNotEquals(Long.MAX_VALUE, reset)

        // Stored MAX epoch: threshold record and
        // reset both land on a distinct epoch.
        val identity = context.getSharedPreferences(
            "one_crore_widget_identity_prefs", Context.MODE_PRIVATE
        )
        identity.edit()
            .putLong("unsynced_tap_epoch", Long.MAX_VALUE)
            .putLong("unsynced_tap_count", 99L)
            .commit()
        assertTrue(
            WidgetAndFloatingBridge.recordUnsyncedTap(context)
        )
        var epoch = identity.getLong("unsynced_tap_epoch", 0L)
        assertTrue(epoch > 0L)
        assertNotEquals(Long.MAX_VALUE, epoch)
        assertEquals(
            0L, identity.getLong("unsynced_tap_count", -1L)
        )
        identity.edit()
            .putLong("unsynced_tap_epoch", Long.MAX_VALUE)
            .commit()
        WidgetAndFloatingBridge.resetUnsyncedTapCount(context)
        epoch = identity.getLong("unsynced_tap_epoch", 0L)
        assertTrue(epoch > 0L)
        assertNotEquals(Long.MAX_VALUE, epoch)

        // Group batch: pure states + stored MAX.
        assertEquals(
            42L to false,
            GroupRepository.nextGroupFloatingTapState(41L)
        )
        assertEquals(
            0L to true,
            GroupRepository.nextGroupFloatingTapState(99L)
        )
        assertEquals(
            0L to true,
            GroupRepository.nextGroupFloatingTapState(
                Long.MAX_VALUE
            )
        )
        assertEquals(
            1L to false,
            GroupRepository.nextGroupFloatingTapState(-5L)
        )
        val groupPrefs = context.getSharedPreferences(
            "one_crore_groups_store_prefs", Context.MODE_PRIVATE
        )
        groupPrefs.edit()
            .putLong("group_floating_unsynced_taps", Long.MAX_VALUE)
            .commit()
        assertTrue(
            GroupRepository
                .recordFloatingTapForGroupBatchSync(context)
        )
        assertEquals(
            0L,
            groupPrefs.getLong("group_floating_unsynced_taps", -1L)
        )
        groupPrefs.edit()
            .putLong("group_floating_unsynced_taps", 41L)
            .commit()
        assertFalse(
            GroupRepository
                .recordFloatingTapForGroupBatchSync(context)
        )
        assertEquals(
            42L,
            groupPrefs.getLong("group_floating_unsynced_taps", -1L)
        )
    }

    // Minor: arithmetic chunk count; set fingerprint
    // is type-aware ({1} vs {"1"} distinct markers).
    @Test
    fun chunkCountArithmeticAndSetTypeFingerprint() {
        assertEquals(0, corruptRawChunkCount(0))
        assertEquals(1, corruptRawChunkCount(1))
        assertEquals(
            1, corruptRawChunkCount(CORRUPT_RAW_CHUNK_CHARS)
        )
        assertEquals(
            2, corruptRawChunkCount(CORRUPT_RAW_CHUNK_CHARS + 1)
        )
        assertEquals(
            CORRUPT_RAW_MAX_CHUNKS,
            corruptRawChunkCount(
                CORRUPT_RAW_CHUNK_CHARS * CORRUPT_RAW_MAX_CHUNKS
            )
        )

        prefs.preserveCorruptRaw("typed", setOf<Any>(1))
        val markerAfterInt = prefs.getString(
            "typed#corrupt_raw#marker", null
        )!!
        prefs.preserveCorruptRaw("typed", setOf<Any>("1"))
        val markerAfterString = prefs.getString(
            "typed#corrupt_raw#marker", null
        )!!
        // Distinct fingerprint recorded (repr "1" was
        // already preserved, so no duplicate entry).
        assertNotEquals(markerAfterInt, markerAfterString)
        assertEquals(
            "1", prefs.readPreservedCorruptRaw("typed")
        )
        // Exact repeat short-circuits: marker stable.
        prefs.preserveCorruptRaw("typed", setOf<Any>("1"))
        assertEquals(
            markerAfterString,
            prefs.getString("typed#corrupt_raw#marker", null)
        )
    }
}
